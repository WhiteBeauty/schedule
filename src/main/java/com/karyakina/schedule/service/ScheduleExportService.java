package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.StudyGroup;
import com.karyakina.schedule.dto.MonthEventDto;
import com.karyakina.schedule.dto.MonthLessonDto;
import com.karyakina.schedule.dto.SpecialEventDtos.UnresolvedRow;
import com.karyakina.schedule.repository.StudyGroupRepository;
import com.karyakina.schedule.service.generator.GenerationGrid;
import com.karyakina.schedule.util.AcademicYearUtil;
import lombok.RequiredArgsConstructor;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;

import java.awt.font.FontRenderContext;
import java.awt.font.LineBreakMeasurer;
import java.awt.font.TextAttribute;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.text.AttributedString;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ScheduleExportService {

    private static final int GROUPS_PER_SHEET = 7;
    private static final String FONT = "Times New Roman";
    private static final short BODY_POINTS = 10;
    private static final FontRenderContext FONT_CONTEXT = new FontRenderContext(null, true, true);
    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("dd.MM");
    private static final DateTimeFormatter FULL_DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final Comparator<TimeSlot> SLOT_ORDER = Comparator.comparing(TimeSlot::start).thenComparing(TimeSlot::end);

    private final StudyGroupRepository groupRepository;
    private final MonthScheduleService calendar;

    private record TimeSlot(LocalTime start, LocalTime end) {
        private static TimeSlot of(MonthLessonDto lesson) {
            return new TimeSlot(LocalTime.parse(lesson.startTime()), LocalTime.parse(lesson.endTime()));
        }
    }

    public byte[] exportMonth(int academicYear, int month, String orgName, String directorName,
                              boolean includeTeachers, Long teacherId, Long groupId) throws IOException {
        var period = AcademicYearUtil.monthOf(academicYear, month);
        LocalDate monthStart = period.atDay(1);
        LocalDate monthEnd = period.atEndOfMonth();
        var schedule = calendar.getRange(monthStart, monthEnd, academicYear, teacherId, groupId, false);

        var lessonsByDate = schedule.lessons().stream().collect(Collectors.groupingBy(MonthLessonDto::date));
        Map<LocalDate, List<MonthEventDto>> eventsByDate = new HashMap<>();
        for (var event : schedule.events()) {
            LocalDate start = event.startDate().isBefore(monthStart) ? monthStart : event.startDate();
            for (LocalDate day = start; !day.isAfter(event.endDate()) && !day.isAfter(monthEnd); day = day.plusDays(1)) {
                if (AcademicYearUtil.isWorkDay(day)) eventsByDate.computeIfAbsent(day, key -> new ArrayList<>()).add(event);
            }
        }
        Set<Long> groupIds = new HashSet<>();
        schedule.lessons().forEach(l -> groupIds.add(l.groupId()));
        schedule.events().forEach(e -> groupIds.add(e.groupId()));
        List<StudyGroup> groups = groupRepository.findAllById(groupIds).stream().sorted(Comparator.comparing(StudyGroup::getName)).toList();

        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            var styles = new Styles(workbook);
            for (LocalDate week = monthStart.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)); !week.isAfter(monthEnd); week = week.plusWeeks(1)) {
                List<LocalDate> days = new ArrayList<>();
                Set<Long> weekGroupIds = new HashSet<>();
                for (LocalDate date = week; !date.isAfter(week.plusDays(6)); date = date.plusDays(1)) {
                    if (date.isBefore(monthStart) || date.isAfter(monthEnd)) continue;
                    var lessons = lessonsByDate.getOrDefault(date, List.of());
                    var events = eventsByDate.getOrDefault(date, List.of());
                    if (AcademicYearUtil.isWorkDay(date) || !lessons.isEmpty() || !events.isEmpty()) days.add(date);
                    lessons.forEach(l -> weekGroupIds.add(l.groupId()));
                    events.forEach(e -> weekGroupIds.add(e.groupId()));
                }
                List<StudyGroup> weekGroups = groups.stream().filter(group -> weekGroupIds.contains(group.getId())).toList();
                for (int first = 0; first < weekGroups.size(); first += GROUPS_PER_SHEET) {
                    var sheetGroups = weekGroups.subList(first, Math.min(first + GROUPS_PER_SHEET, weekGroups.size()));
                    String name = SHORT_DATE.format(days.getFirst());
                    if (days.size() > 1) name += "–" + SHORT_DATE.format(days.getLast());
                    if (first != 0) name += " (" + (first / GROUPS_PER_SHEET + 1) + ")";
                    Sheet sheet = workbook.createSheet(name);
                    buildWeek(sheet, styles, days, sheetGroups, lessonsByDate, eventsByDate, orgName, directorName, includeTeachers);
                }
            }

            if (workbook.getNumberOfSheets() == 0) {
                Sheet sheet = workbook.createSheet("Нет занятий");
                sheet.setDisplayGridlines(false);
                sheet.setColumnWidth(0, 40 * 256);
                textCell(sheet.createRow(0), 0, "Нет занятий за " + DateTimeFormatter.ofPattern("MM.yyyy").format(monthStart), styles.body);
                sheet.setDefaultRowHeightInPoints(16);
            }
            workbook.write(output);
            return output.toByteArray();
        }
    }

    public byte[] exportUnresolved(List<UnresolvedRow> rows) throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            var styles = new Styles(workbook);
            writeUnresolvedSheet(workbook.createSheet("Не вставшие пары"), styles,
                    rows.stream().filter(row -> !"HOURS".equals(row.kind())).toList());
            writeUnresolvedSheet(workbook.createSheet("Часы до плана"), styles,
                    rows.stream().filter(row -> "HOURS".equals(row.kind())).toList());
            workbook.write(output);
            return output.toByteArray();
        }
    }

    private void writeUnresolvedSheet(Sheet sheet, Styles styles, List<UnresolvedRow> entries) {
        String[] headers = {"Семестр", "Когда", "Время", "Дисциплина", "Группа", "Преподаватель", "Часы", "Единица", "Причина"};
        int[] widths = {12, 21, 12, 34, 24, 28, 10, 12, 62};
        Row header = sheet.createRow(0);
        header.setHeightInPoints(23);
        for (int col = 0; col < headers.length; col++) {
            sheet.setColumnWidth(col, widths[col] * 256);
            textCell(header, col, headers[col], styles.header);
        }
        var workbook = sheet.getWorkbook();
        var formats = workbook.createDataFormat();
        var dateStyle = workbook.createCellStyle();
        dateStyle.cloneStyleFrom(styles.centered);
        dateStyle.setDataFormat(formats.getFormat("dd.mm.yyyy"));
        var timeStyle = workbook.createCellStyle();
        timeStyle.cloneStyleFrom(styles.centered);
        timeStyle.setDataFormat(formats.getFormat("hh:mm"));

        int index = 1;
        for (UnresolvedRow entry : entries) {
            Row row = sheet.createRow(index++);
            numberCell(row, 0, entry.semester(), styles.centered);
            if (entry.originalDate() != null) {
                Cell date = row.createCell(1);
                date.setCellValue(entry.originalDate());
                date.setCellStyle(dateStyle);
            } else {
                textCell(row, 1, "WEEKLY".equals(entry.kind()) ? "Каждую неделю" : "", styles.centered);
            }
            if (entry.originalStartTime() != null) {
                Cell time = row.createCell(2);
                time.setCellValue(entry.originalStartTime().toSecondOfDay() / 86400.0);
                time.setCellStyle(timeStyle);
            }
            textCell(row, 3, entry.disciplineName(), styles.body);
            textCell(row, 4, entry.groupName(), styles.body);
            textCell(row, 5, entry.teacherName(), styles.body);
            numberCell(row, 6, entry.hours(), styles.centered);
            textCell(row, 7, "WEEKLY".equals(entry.kind()) ? "ч/нед" : "ч", styles.centered);
            textCell(row, 8, entry.reason(), styles.body);
            float height = 16;
            for (int col : new int[]{3, 4, 5, 8}) {
                height = Math.max(height, rowHeight(row.getCell(col).getStringCellValue(), sheet.getColumnWidthInPixels(col), false));
            }
            row.setHeightInPoints(height);
        }
        sheet.setDisplayGridlines(false);
        sheet.createFreezePane(0, 1);
        sheet.setAutoFilter(new CellRangeAddress(0, entries.size(), 0, headers.length - 1));
    }

    private static void numberCell(Row row, int col, Integer value, CellStyle style) {
        Cell cell = row.createCell(col);
        cell.setCellStyle(style);
        if (value != null) cell.setCellValue(value);
    }

    private void buildWeek(Sheet sheet, Styles styles, List<LocalDate> days, List<StudyGroup> groups,
                           Map<LocalDate, List<MonthLessonDto>> lessons, Map<LocalDate, List<MonthEventDto>> events,
                           String orgName, String directorName, boolean includeTeachers) {
        int lastCol = 1 + groups.size() * 2;
        sheet.setColumnWidth(0, 4 * 256);
        sheet.setColumnWidth(1, 13 * 256);
        for (int col = 2; col <= lastCol; col += 2) {
            sheet.setColumnWidth(col, 18 * 256);
            sheet.setColumnWidth(col + 1, 7 * 256);
        }
        sheet.setDisplayGridlines(false);
        sheet.setDefaultRowHeightInPoints(15);
        float fullWidth = 0;
        for (int col = 0; col <= lastCol; col++) fullWidth += sheet.getColumnWidthInPixels(col);

        int index = 0;
        mergedLine(sheet, index++, lastCol, "РАСПИСАНИЕ ЗАНЯТИЙ", styles.title, 21);
        if (orgName != null && !orgName.isBlank()) {
            mergedLine(sheet, index++, lastCol, orgName.strip(), styles.period, rowHeight(orgName.strip(), fullWidth, false));
        }
        String range = FULL_DATE.format(days.getFirst());
        if (days.size() > 1) range += " – " + FULL_DATE.format(days.getLast());
        mergedLine(sheet, index++, lastCol, range, styles.period, 17);
        if (directorName != null && !directorName.isBlank()) {
            String approval = "Утверждаю   ______________   " + directorName.strip();
            mergedLine(sheet, index++, lastCol, approval, styles.approval, rowHeight(approval, fullWidth, false));
        }
        Row header = sheet.createRow(index++);
        setHeader(sheet, styles, header, groups);
        int headersEnd = header.getRowNum();

        Set<Long> groupIds = groups.stream().map(StudyGroup::getId).collect(Collectors.toSet());
        for (LocalDate date : days) {
            Row day = sheet.createRow(index++);
            day.setHeightInPoints(17);
            for (int col = 0; col <= lastCol; col++) day.createCell(col).setCellStyle(styles.day);
            day.getCell(0).setCellValue(date);
            sheet.addMergedRegion(new CellRangeAddress(day.getRowNum(), day.getRowNum(), 0, lastCol));

            var dayEvents = events.getOrDefault(date, List.of()).stream().filter(e -> groupIds.contains(e.groupId()))
                    .collect(Collectors.groupingBy(MonthEventDto::groupId));
            if (!dayEvents.isEmpty()) {
                Row blocks = sheet.createRow(index++);
                float height = 15;
                textCell(blocks, 0, "", styles.centered);
                textCell(blocks, 1, "Блок", styles.centered);
                for (int g = 0; g < groups.size(); g++) {
                    int col = 2 + g * 2;
                    String text = dayEvents.getOrDefault(groups.get(g).getId(), List.of()).stream()
                            .map(event -> includeTeachers ? withTeacher(eventName(event), event.teacherName()) : eventName(event))
                            .collect(Collectors.joining("\n"));
                    textCell(blocks, col, text, styles.body);
                    textCell(blocks, col + 1, "", styles.centered);
                    height = Math.max(height, rowHeight(text, sheet.getColumnWidthInPixels(col), false));
                }
                blocks.setHeightInPoints(height);
            }

            var slots = new TreeMap<TimeSlot, List<MonthLessonDto>>(SLOT_ORDER);
            for (var lesson : lessons.getOrDefault(date, List.of())) {
                if (groupIds.contains(lesson.groupId())) slots.computeIfAbsent(TimeSlot.of(lesson), key -> new ArrayList<>()).add(lesson);
            }
            for (var slot : slots.entrySet()) {
                Row row = sheet.createRow(index++);
                TimeSlot time = slot.getKey();
                int pairIdx = GenerationGrid.pairIndex(time.start());
                if (pairIdx >= 0) {
                    Cell number = row.createCell(0);
                    number.setCellValue(pairIdx * 2 + 1);
                    number.setCellStyle(styles.centered);
                } else {
                    textCell(row, 0, "", styles.centered);
                }
                textCell(row, 1, TIME.format(time.start()) + "–" + TIME.format(time.end()), styles.centered);
                var byGroup = slot.getValue().stream().collect(Collectors.groupingBy(MonthLessonDto::groupId));
                float height = 15;
                for (int g = 0; g < groups.size(); g++) {
                    var groupLessons = byGroup.getOrDefault(groups.get(g).getId(), List.of());
                    int col = 2 + g * 2;
                    String subjects = groupLessons.stream()
                            .map(lesson -> includeTeachers ? withTeacher(lesson.disciplineName(), lesson.actualTeacherName()) : lesson.disciplineName())
                            .collect(Collectors.joining("\n"));
                    String rooms = groupLessons.stream().map(l -> room(l.classroom())).collect(Collectors.joining("\n"));
                    textCell(row, col, subjects, styles.body);
                    textCell(row, col + 1, rooms, styles.centered);
                    height = Math.max(height, rowHeight(subjects, sheet.getColumnWidthInPixels(col), false));
                    height = Math.max(height, rowHeight(rooms, sheet.getColumnWidthInPixels(col + 1), false));
                }
                row.setHeightInPoints(height);
            }
        }

        sheet.createFreezePane(2, headersEnd + 1);
        sheet.setFitToPage(true);
        sheet.setHorizontallyCenter(true);
        var print = sheet.getPrintSetup();
        print.setLandscape(true);
        print.setPaperSize(PrintSetup.A4_PAPERSIZE);
        print.setFitWidth((short) 1);
        print.setFitHeight((short) 0);
        for (short side : new short[]{Sheet.LeftMargin, Sheet.RightMargin, Sheet.TopMargin, Sheet.BottomMargin}) {
            sheet.setMargin(side, 0.25);
        }
        sheet.setRepeatingRows(new CellRangeAddress(0, headersEnd, -1, -1));
        sheet.getWorkbook().setPrintArea(sheet.getWorkbook().getSheetIndex(sheet), 0, lastCol, 0, sheet.getLastRowNum());
    }

    private void setHeader(Sheet sheet, Styles styles, Row header, List<StudyGroup> groups) {
        textCell(header, 0, "№", styles.header);
        textCell(header, 1, "Время", styles.header);
        float height = 24;
        for (int g = 0; g < groups.size(); g++) {
            StudyGroup group = groups.get(g);
            String name = group.getCourse() == null ? group.getName() : group.getName() + "\n" + group.getCourse() + "-й курс";
            int col = 2 + g * 2;
            textCell(header, col, name, styles.header);
            textCell(header, col + 1, "Каб.", styles.header);
            height = Math.max(height, rowHeight(name, sheet.getColumnWidthInPixels(col), true));
        }
        header.setHeightInPoints(height);
    }

    private static String room(String name) {
        return name == null ? "" : name.strip().replaceFirst("(?iu)^(?:ауд(?:итория)?|каб(?:инет)?)\\.?\\s+(?:№\\s*)?(?=\\d)", "");
    }

    private static String withTeacher(String subject, String teacherName) {
        return teacherName == null || teacherName.isBlank() ? subject : subject + "\n" + teacherName;
    }

    private static String eventName(MonthEventDto event) {
        return event.disciplineName() == null ? event.typeLabel() : event.typeLabel() + " — " + event.disciplineName();
    }

    private static float rowHeight(String text, float width, boolean bold) {
        var font = new java.awt.Font(FONT, bold ? java.awt.Font.BOLD : java.awt.Font.PLAIN, BODY_POINTS)
                .deriveFont(BODY_POINTS * 96f / 72);
        int lines = 0;
        for (String line : text.split("\\R", -1)) {
            if (line.isEmpty()) { lines++; continue; }
            var attributed = new AttributedString(line);
            attributed.addAttribute(TextAttribute.FONT, font);
            var wrapping = new LineBreakMeasurer(attributed.getIterator(), FONT_CONTEXT);
            while (wrapping.getPosition() < line.length()) {
                wrapping.nextLayout(Math.max(8, width * 0.9f - 8));
                lines++;
            }
        }
        return Math.min(409, lines == 1 ? 15 : 5 + lines * 12.5f);
    }

    private static void mergedLine(Sheet sheet, int index, int lastCol, String text, CellStyle style, float height) {
        Row row = sheet.createRow(index);
        row.setHeightInPoints(height);
        textCell(row, 0, text, style);
        sheet.addMergedRegion(new CellRangeAddress(index, index, 0, lastCol));
    }

    private static void textCell(Row row, int col, String text, CellStyle style) {
        Cell cell = row.createCell(col);
        cell.setCellValue(text);
        cell.setCellStyle(style);
    }

    private static class Styles {
        final CellStyle title;
        final CellStyle period;
        final CellStyle approval;
        final CellStyle header;
        final CellStyle day;
        final CellStyle body;
        final CellStyle centered;

        Styles(XSSFWorkbook workbook) {
            var normal = workbook.getFontAt(0);
            normal.setFontName(FONT);
            normal.setFontHeightInPoints(BODY_POINTS);
            normal.setScheme(FontScheme.NONE);
            var bold = workbook.createFont();
            bold.setFontName(FONT);
            bold.setFontHeightInPoints(BODY_POINTS);
            bold.setBold(true);
            var heading = workbook.createFont();
            heading.setFontName(FONT);
            heading.setFontHeightInPoints((short) 14);
            heading.setBold(true);

            body = style(workbook, normal, HorizontalAlignment.LEFT);
            body.setBorderBottom(BorderStyle.HAIR);
            body.setBottomBorderColor(IndexedColors.GREY_25_PERCENT.getIndex());
            body.setBorderRight(BorderStyle.HAIR);
            body.setRightBorderColor(IndexedColors.GREY_25_PERCENT.getIndex());
            centered = workbook.createCellStyle();
            centered.cloneStyleFrom(body);
            centered.setAlignment(HorizontalAlignment.CENTER);
            title = style(workbook, heading, HorizontalAlignment.CENTER);
            period = style(workbook, normal, HorizontalAlignment.CENTER);
            approval = style(workbook, normal, HorizontalAlignment.RIGHT);
            header = style(workbook, bold, HorizontalAlignment.CENTER);
            header.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            header.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            header.setBorderBottom(BorderStyle.THIN);
            day = style(workbook, bold, HorizontalAlignment.LEFT);
            day.setDataFormat(workbook.createDataFormat().getFormat("[$-0419]dddd dd.mm.yyyy"));
            day.setBorderBottom(BorderStyle.THIN);
            day.setBottomBorderColor(IndexedColors.GREY_40_PERCENT.getIndex());
        }

        private static CellStyle style(Workbook workbook, Font font, HorizontalAlignment horizontal) {
            var style = workbook.createCellStyle();
            style.setFont(font);
            style.setAlignment(horizontal);
            style.setVerticalAlignment(VerticalAlignment.CENTER);
            style.setWrapText(true);
            return style;
        }
    }
}

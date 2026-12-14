package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.LessonInstance;
import com.karyakina.schedule.domain.MonthlyRecord;
import com.karyakina.schedule.domain.Schedule;
import com.karyakina.schedule.domain.SickLeave;
import com.karyakina.schedule.domain.TeacherLoad;
import com.karyakina.schedule.repository.LessonInstanceRepository;
import com.karyakina.schedule.repository.MonthlyRecordRepository;
import com.karyakina.schedule.repository.ScheduleRepository;
import com.karyakina.schedule.repository.TeacherLoadRepository;
import com.karyakina.schedule.repository.SpecialEventRepository;
import com.karyakina.schedule.repository.SickLeaveRepository;
import com.karyakina.schedule.util.AcademicYearUtil;
import com.karyakina.schedule.util.ScheduleOccurrence;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.DayOfWeek;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.stream.Collectors;
import org.springframework.transaction.annotation.Transactional;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
@RequiredArgsConstructor
public class HourAccountingService {

    private final TeacherLoadRepository loadRepository;
    private final LessonInstanceRepository lessonInstanceRepository;
    private final ScheduleRepository scheduleRepository;
    private final MonthlyRecordRepository monthlyRecordRepository;
    private final SpecialEventRepository eventRepository;
    private final SickLeaveRepository sickLeaveRepository;
    private final MonthScheduleService calendar;
    private final Clock clock;

    @Data
    @Builder
    public static class LoadHoursSummary {
        private Long loadId;
        private String teacherName;
        private String disciplineName;
        private String groupName;
        private int semester;
        private int plannedHours;
        private int conductedHours;
        private int remainingHours;
    }

    @Data
    @Builder
    public static class PeriodHoursSummary {
        private Long loadId;
        private String teacherName;
        private String disciplineName;
        private String groupName;
        private int plannedHours;
        private int elapsedHours;
        private int conductedHours;
        private int remainingHours;
    }

    private static class PeriodTotals {
        int elapsed;
        int credited;
        int remaining;
    }

    // вычитано за семестр одна формула для всех вкладок
    public int conductedInSemester(TeacherLoad load, int semester, LocalDate today) {
        return conductedInSemester(load, semester, today, monthlyRecordRepository.findByTeacherLoadId(load.getId()));
    }

    public int conductedInSemester(TeacherLoad load, int semester, LocalDate today, List<MonthlyRecord> records) {
        if (today.isBefore(AcademicYearUtil.semesterStart(semester, load.getAcademicYear()))) return 0;
        int inSemester = 0;
        int allMonths = 0;
        for (MonthlyRecord r : records) {
            if (r.getYear() != null && load.getAcademicYear() != null && !r.getYear().equals(load.getAcademicYear())) {
                continue;
            }
            int hours = r.getConductedHoursOrZero();
            allMonths += hours;
            int month = r.getMonth() == null ? 0 : r.getMonth();
            if (AcademicYearUtil.semesterOfMonth(month) == semester
                    && AcademicYearUtil.accountingMonthStarted(load.getAcademicYear(), month, today)) inSemester += hours;
        }
        // старые ручные правки без месяца считаем в текущий семестр
        int manualExtra = Math.max(0, nz(load.getReadHours()) - allMonths);
        if (manualExtra > 0 && AcademicYearUtil.semesterOfDate(today) == semester
                && AcademicYearUtil.academicYearOf(today) == nz(load.getAcademicYear())) {
            inSemester += manualExtra;
        }
        return inSemester;
    }

    public static int plannedInSemester(TeacherLoad load, int semester) {
        return switch (semester) {
            case 1 -> nz(load.getFirstSemesterHours());
            case 2 -> nz(load.getSecondSemesterHours());
            default -> 0;
        };
    }

    record CreditBalance(int creditedInSemester, int coveredInSemester, int remainingInYear) {
        int remaining(int semesterPlan) {
            return Math.max(0, Math.min(semesterPlan - creditedInSemester - coveredInSemester, remainingInYear));
        }

        int effectivePlan(int semesterPlan) {
            return (int) Math.min(semesterPlan, (long) creditedInSemester + coveredInSemester + remainingInYear);
        }
    }

    CreditBalance creditBalance(TeacherLoad load, int semester, LocalDate today, List<MonthlyRecord> records) {
        long used = reportedYearHours(load, records, today);
        int coveredInSemester = 0;
        for (var coverage : lessonInstanceRepository.findHoursCoveredOutsideLoad(load.getId(), load.getAcademicYear())) {
            int hours = nz(coverage.getHours());
            used += hours;
            if (AcademicYearUtil.semesterOfDate(coverage.getLessonDate()) == semester) coveredInSemester += hours;
        }
        int remaining = (int) Math.max(0, nz(load.getPlannedHours()) - used);
        return new CreditBalance(conductedInSemester(load, semester, today, records), coveredInSemester, remaining);
    }

    private static long reportedYearHours(TeacherLoad load, List<MonthlyRecord> records, LocalDate today) {
        int year = load.getAcademicYear();
        if (today.isBefore(AcademicYearUtil.semesterStart(1, year))) return 0;
        long ledger = 0;
        long reported = 0;
        for (MonthlyRecord record : records) {
            if (record.getYear() != null && !record.getYear().equals(year)) continue;
            int hours = record.getConductedHoursOrZero();
            ledger += hours;
            if (record.getMonth() != null && AcademicYearUtil.accountingMonthStarted(year, record.getMonth(), today)) {
                reported += hours;
            }
        }
        return reported + Math.max(0, nz(load.getReadHours()) - ledger);
    }

    int remainingForCredit(TeacherLoad load, int semester) {
        if (Boolean.TRUE.equals(load.getOverload())) return Integer.MAX_VALUE;
        if (semester < 1 || semester > 2) return 0;
        var records = monthlyRecordRepository.findByTeacherLoadId(load.getId());
        return creditBalance(load, semester, LocalDate.now(clock), records).remaining(plannedInSemester(load, semester));
    }

    void requireAdditionalCredit(TeacherLoad load, int semester, int hours) {
        if (hours <= 0) return;
        int available = remainingForCredit(load, semester);
        if (hours > available) throw new CreditRejectedException("По учебному плану можно зачесть ещё " + available + " ч.");
    }

    void requireStartedMonth(TeacherLoad load, int month, int delta) {
        if (delta > 0 && !AcademicYearUtil.accountingMonthStarted(load.getAcademicYear(), month, LocalDate.now(clock))) {
            throw new CreditRejectedException("Часы можно зачесть после начала учебного периода.");
        }
    }

    public static final class CreditRejectedException extends IllegalArgumentException {
        CreditRejectedException(String message) {
            super(message);
        }
    }

    @Transactional(readOnly = true)
    public List<PeriodHoursSummary> getWeeklySummary(Integer academicYear, Long teacherId) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate monday = now.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        int year = academicYear != null ? academicYear : AcademicYearUtil.academicYearOf(now.toLocalDate());
        return getPeriodSummary(year, teacherId, monday, monday.plusDays(4), now, null);
    }

    @Transactional(readOnly = true)
    public List<PeriodHoursSummary> getMonthlySummary(Integer academicYear, Long teacherId, Integer month) {
        LocalDateTime now = LocalDateTime.now(clock);
        int year = academicYear != null ? academicYear : AcademicYearUtil.academicYearOf(now.toLocalDate());
        var period = AcademicYearUtil.monthOf(year, month == null ? now.getMonthValue() : month);
        return getPeriodSummary(year, teacherId, period.atDay(1), period.atEndOfMonth(), now, period.getMonthValue());
    }

    private List<PeriodHoursSummary> getPeriodSummary(int year, Long teacherId, LocalDate from, LocalDate to,
                                                      LocalDateTime now, Integer accountingMonth) {
        List<TeacherLoad> loads = teacherId != null
                ? loadRepository.findByTeacherIdAndAcademicYear(teacherId, year)
                : loadRepository.findByAcademicYear(year);
        if (loads.isEmpty()) return List.of();
        Set<Long> loadIds = loads.stream().map(TeacherLoad::getId).collect(Collectors.toSet());
        Map<Long, List<SickLeave>> absences = sickLeaveRepository.findByStartDateLessThanEqualAndEndDateGreaterThanEqual(to, from)
                .stream().collect(Collectors.groupingBy(leave -> leave.getTeacher().getId()));
        Map<Long, PeriodTotals> totalsByLoad = new HashMap<>();
        for (var lesson : calendar.getRange(from, to, year, teacherId, null, false).lessons()) {
            if (!loadIds.contains(lesson.teacherLoadId()) || AcademicYearUtil.academicYearOf(lesson.date()) != year) continue;
            boolean ended = !lesson.date().atTime(LocalTime.parse(lesson.endTime())).isAfter(now);
            if (ended && "PLANNED".equals(lesson.status()) && lesson.actualTeacherId() != null
                    && absences.getOrDefault(lesson.actualTeacherId(), List.of()).stream()
                    .anyMatch(leave -> !lesson.date().isBefore(leave.getStartDate()) && !lesson.date().isAfter(leave.getEndDate()))) continue;
            PeriodTotals totals = totalsByLoad.computeIfAbsent(lesson.teacherLoadId(), id -> new PeriodTotals());
            if (ended) {
                totals.elapsed += lesson.durationHours();
                if (lesson.credited()) totals.credited += lesson.durationHours();
            } else {
                totals.remaining += lesson.durationHours();
            }
        }
        Map<Long, Integer> monthLedger = new HashMap<>();
        if (accountingMonth != null && AcademicYearUtil.accountingMonthStarted(year, accountingMonth, now.toLocalDate())) {
            for (MonthlyRecord rec : monthlyRecordRepository.findByTeacherLoadIdInAndYearAndMonth(loadIds, year, accountingMonth)) {
                if (rec.getConductedHours() == null) continue;
                monthLedger.merge(rec.getTeacherLoad().getId(), rec.getConductedHours(), Integer::sum);
            }
        }
        List<PeriodHoursSummary> result = new ArrayList<>();
        for (TeacherLoad load : loads) {
            PeriodTotals totals = totalsByLoad.get(load.getId());
            int monthHours = monthLedger.getOrDefault(load.getId(), 0);
            if (totals == null && monthHours == 0) continue;
            if (totals == null) totals = new PeriodTotals();
            result.add(PeriodHoursSummary.builder()
                    .loadId(load.getId())
                    .teacherName(teacherName(load))
                    .disciplineName(load.getDiscipline().getName())
                    .groupName(load.getGroup().getName())
                    .plannedHours(totals.elapsed + totals.remaining)
                    .elapsedHours(totals.elapsed)
                    .conductedHours(monthLedger.getOrDefault(load.getId(), totals.credited))
                    .remainingHours(totals.remaining)
                    .build());
        }
        result.sort(Comparator.comparing(PeriodHoursSummary::getTeacherName)
                .thenComparing(PeriodHoursSummary::getDisciplineName).thenComparing(PeriodHoursSummary::getGroupName));
        return result;
    }

    public List<LoadHoursSummary> getSummary(Integer academicYear, Integer semester, Long teacherId) {
        int year = academicYear != null ? academicYear : AcademicYearUtil.getCurrentAcademicYearStart();
        int sem = semester != null ? semester : AcademicYearUtil.getCurrentSemester();
        LocalDate today = LocalDate.now(clock);

        List<TeacherLoad> loads = teacherId != null
                ? loadRepository.findByTeacherIdAndAcademicYear(teacherId, year)
                : loadRepository.findByAcademicYear(year);

        List<LoadHoursSummary> result = new ArrayList<>();
        for (TeacherLoad load : loads) {
            int planned = sem == 2 ? nz(load.getSecondSemesterHours()) : nz(load.getFirstSemesterHours());
            int conducted = conductedInSemester(load, sem, today);
            if (planned == 0 && conducted == 0) continue;
            result.add(LoadHoursSummary.builder()
                    .loadId(load.getId())
                    .teacherName(teacherName(load))
                    .disciplineName(load.getDiscipline() != null ? load.getDiscipline().getName() : "")
                    .groupName(load.getGroup() != null ? load.getGroup().getName() : "")
                    .semester(sem)
                    .plannedHours(planned)
                    .conductedHours(conducted)
                    .remainingHours(Math.max(0, planned - conducted))
                    .build());
        }
        result.sort(Comparator.comparing(LoadHoursSummary::getTeacherName)
                .thenComparing(LoadHoursSummary::getDisciplineName));
        return result;
    }

    public record LoadProgress(int expectedHours, String status, String label, int plannedHours, int readHours,
                               LocalDate firstDate, String discipline, String groupName) {}

    @Transactional(readOnly = true)
    public Map<Long, LoadProgress> progressToDate(int year, Integer semester, Long teacherId) {
        if (semester != null && semester != 1 && semester != 2) throw new IllegalArgumentException("Неверный семестр");
        var now = LocalDateTime.now(clock);
        LocalDate from = AcademicYearUtil.semesterStart(semester == null ? 1 : semester, year);
        LocalDate to = AcademicYearUtil.semesterEnd(semester == null ? 2 : semester, year);
        List<TeacherLoad> loads = teacherId == null ? loadRepository.findByAcademicYear(year) : loadRepository.findByTeacherIdAndAcademicYear(teacherId, year);
        if (loads.isEmpty()) return Map.of();
        Set<Long> loadIds = loads.stream().map(TeacherLoad::getId).collect(Collectors.toSet());
        Map<Long, List<MonthlyRecord>> months = monthlyRecordRepository.findByTeacherLoadIdIn(loadIds).stream()
                .collect(Collectors.groupingBy(m -> m.getTeacherLoad().getId()));
        var events = eventRepository.findByAcademicYear(year);
        var blocks = events.stream().filter(e -> e.getGroup() != null).collect(Collectors.groupingBy(e -> e.getGroup().getId()));
        Map<Long, LocalDate> first = new HashMap<>();
        for (var event : events) {
            if (event.getTeacherLoad() != null && loadIds.contains(event.getTeacherLoad().getId()) && !event.getStartDate().isAfter(to) && !event.getEndDate().isBefore(from)) {
                LocalDate begin = event.getStartDate().isBefore(from) ? from : event.getStartDate();
                first.merge(event.getTeacherLoad().getId(), begin, (a,b) -> a.isBefore(b) ? a : b);
            }
        }
        Map<LocalDate, Map<Long, LessonInstance>> journal = new HashMap<>();
        Set<Long> reassignedSchedules = new HashSet<>();
        for (var item : lessonInstanceRepository.findByLessonDateBetween(from, to)) {
            Schedule schedule = item.getSchedule();
            if (schedule == null || schedule.getTeacherLoad() == null) continue;
            if (!loadIds.contains(schedule.getTeacherLoad().getId())) {
                if (item.getTeacherLoad() == null || !loadIds.contains(item.getTeacherLoad().getId())) continue;
                reassignedSchedules.add(schedule.getId());
            }
            journal.computeIfAbsent(item.getLessonDate(), k -> new HashMap<>()).put(schedule.getId(), item);
        }
        Map<Long, Integer> expected = new HashMap<>();
        for (Schedule row : scheduleRepository.findByAcademicYear(year)) {
            var load = row.getTeacherLoad();
            if (load == null || row.getDayOfWeek() == null) continue;
            if (!loadIds.contains(load.getId()) && !reassignedSchedules.contains(row.getId())) continue;
            for (LocalDate day = from.with(TemporalAdjusters.nextOrSame(row.getDayOfWeek()));
                 !day.isAfter(to); day = day.plusWeeks(1)) {
                if (AcademicYearUtil.isVacation(day) || !ScheduleOccurrence.occursOn(row, day, year)) continue;
                LessonInstance item = journal.getOrDefault(day, Map.of()).get(row.getId());
                if (item != null && (item.getStatus() == LessonInstance.Status.CANCELLED || item.getStatus() == LessonInstance.Status.INDEPENDENT_WORK)) continue;
                var scheduledDay = day;
                if (blocks.getOrDefault(load.getGroup().getId(), List.of()).stream().anyMatch(e ->
                        !scheduledDay.isBefore(e.getStartDate()) && !scheduledDay.isAfter(e.getEndDate()))) continue;
                Long credited = item != null && item.getTeacherLoad() != null ? item.getTeacherLoad().getId() : load.getId();
                if (!loadIds.contains(credited)) continue;
                first.merge(credited, day, (a,b) -> a.isBefore(b) ? a : b);
                if (!day.atTime(row.getEndTime()).isAfter(now)) {
                    expected.merge(credited, item != null && item.getDurationHours() != null ? item.getDurationHours() : pairHours(row), Integer::sum);
                }
            }
        }
        Map<Long, LoadProgress> result = new LinkedHashMap<>();
        for (TeacherLoad load : loads) {
            int plan = semester == null ? nz(load.getPlannedHours()) : semester == 1 ? nz(load.getFirstSemesterHours()) : nz(load.getSecondSemesterHours());
            var records = months.getOrDefault(load.getId(), List.of());
            int read = semester == null ? (int) reportedYearHours(load, records, now.toLocalDate())
                    : conductedInSemester(load, semester, now.toLocalDate(), records);
            int due = expected.getOrDefault(load.getId(), 0);
            LocalDate begins = first.get(load.getId());
            String subject = load.getDiscipline().getName();
            String status;
            String label;
            if (Boolean.TRUE.equals(load.getOverload())) { status = "OVERLOAD"; label = "Замены"; }
            else if (plan == 0) { status = "NO_PLAN"; label = "Без плана на период"; }
            else if (read >= plan) { status = "DONE"; label = "Выполнено"; }
            else if (begins == null && ScheduleGeneratorService.isPracticeOrDriving(subject)) {
                status = "PRACTICE"; label = "Блок по плану · даты не назначены";
            } else if (begins != null && begins.isAfter(now.toLocalDate())) {
                status = "LATER"; label = "Начало " + begins.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"));
            } else if (begins == null && read == 0) { status = "NOT_SCHEDULED"; label = "Даты не назначены"; }
            else if (begins != null && due == 0 && read == 0) { status = "LATER"; label = "Занятия назначены"; }
            else if (due == read) { status = "ON_TRACK"; label = "По графику"; }
            else if (due < read) { status = "AHEAD"; label = "Сверх графика +" + (read - due) + " ч"; }
            else { status = due - read <= Math.max(4, due * 0.15) ? "LAG" : "BIG_LAG"; label = "Отстаёт на " + (due - read) + " ч"; }
            result.put(load.getId(), new LoadProgress(due, status, label, plan, read, begins, subject, load.getGroup().getName()));
        }
        return result;
    }

    static int pairHours(Schedule s) {
        long minutes = ChronoUnit.MINUTES.between(s.getStartTime(), s.getEndTime());
        return (int) Math.max(1, Math.round(minutes / 60.0));
    }

    private static String teacherName(TeacherLoad load) {
        return load.getTeacher() != null ? load.getTeacher().getFullName() : "Не назначен";
    }

    private static int nz(Integer v) {
        return v == null ? 0 : v;
    }
}

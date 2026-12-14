package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.Schedule;
import com.karyakina.schedule.domain.SickLeave;
import com.karyakina.schedule.domain.TeacherLoad;
import com.karyakina.schedule.domain.LessonInstance;
import com.karyakina.schedule.domain.SpecialEvent;
import com.karyakina.schedule.dto.MonthLessonDto;
import com.karyakina.schedule.service.generator.GenerationGrid;
import com.karyakina.schedule.repository.ScheduleRepository;
import com.karyakina.schedule.repository.SickLeaveRepository;
import com.karyakina.schedule.repository.TeacherLoadRepository;
import com.karyakina.schedule.repository.MonthlyRecordRepository;
import com.karyakina.schedule.repository.SpecialEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.karyakina.schedule.util.AcademicYearUtil;
import com.karyakina.schedule.util.ScheduleOccurrence;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.List;
import java.util.stream.Collectors;
import java.util.concurrent.locks.ReentrantLock;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Slf4j
public class ScheduleService {

    private final ScheduleRepository scheduleRepository;
    private final SickLeaveRepository sickLeaveRepository;
    private final TeacherLoadRepository loadRepository;
    private final MonthlyRecordRepository recordRepository;
    private final LessonInstanceService lessonInstanceService;
    private final SpecialEventRepository specialEventRepository;
    private final PlatformTransactionManager transactionManager;
    private final ScheduleWriteLock writeLock;
    private final java.time.Clock clock;
    private final MonthScheduleService calendar;
    private final HoursRecalculationService recalculation;
    private final TaskScheduler taskScheduler;

    @Value("${app.auto-deduct-cron:0 */5 6-23 * * *}")
    private String autoDeductCron;

    private final ReentrantLock deductLock = new ReentrantLock();
    private final Set<SemesterRun> checkedCompletedTerms = new HashSet<>();
    private final Map<Integer, Map<Integer, HourChanges>> unprocessedChanges = new HashMap<>();

    public List<Schedule> findByYear(Integer year) {
        return scheduleRepository.findByAcademicYear(year);
    }

    public List<Schedule> findByTeacherIdAndYear(Long teacherId, Integer year) {
        try {
            List<Schedule> schedules = scheduleRepository.findByTeacherLoadTeacherIdAndAcademicYear(teacherId, year);
            System.out.println("Found " + (schedules != null ? schedules.size() : 0) + " schedules for teacher " + teacherId + " year " + year);
            return schedules != null ? schedules : new ArrayList<>();
        } catch (Exception e) {
            System.err.println("Error finding schedules for teacher " + teacherId + ": " + e.getMessage());
            e.printStackTrace();
            return new ArrayList<>();
        }
    }

    public List<Schedule> findByTeacherId(Long teacherId) {
        Integer currentYear = com.karyakina.schedule.util.AcademicYearUtil.getCurrentAcademicYearStart();
        List<Schedule> result = new java.util.ArrayList<>();
        loadRepository.findByTeacherIdAndAcademicYear(teacherId, currentYear).forEach(load -> {
            result.addAll(scheduleRepository.findByTeacherLoadId(load.getId()));
        });
        return result;
    }

    private void validateSlot(Schedule proposed, Long excludedId) {
        TeacherLoad load = proposed.getTeacherLoad();
        int year = proposed.getAcademicYear();
        int semester = proposed.getSemester();
        if (semester != 1 && semester != 2) throw new IllegalStateException("Выберите семестр");
        if (!proposed.getStartTime().isBefore(proposed.getEndTime())) {
            throw new IllegalStateException("Время окончания должно быть позже начала");
        }
        if (proposed.getClassroom() == null || proposed.getClassroom().isBlank()) {
            throw new IllegalStateException("Укажите аудиторию");
        }
        Integer week = proposed.getAcademicWeek();
        LocalDate first = AcademicYearUtil.semesterStart(semester, year);
        LocalDate last = AcademicYearUtil.semesterEnd(semester, year);
        if (week != null) {
            LocalDate date = ScheduleOccurrence.dateOf(year, week, proposed.getDayOfWeek());
            if (date.isBefore(first) || date.isAfter(last) || AcademicYearUtil.isVacation(date)) {
                throw new IllegalStateException("Дата пары должна быть учебным днём её семестра");
            }
        }
        var published = calendar.getRange(first, last, year, null, null, false).lessons();
        Map<LocalDate, List<MonthLessonDto>> days = new HashMap<>();
        Map<Integer, Integer> groupWeeks = new HashMap<>();
        Long groupId = load.getGroup().getId();
        for (var lesson : published) {
            if (excludedId != null && excludedId.equals(lesson.scheduleId())) continue;
            days.computeIfAbsent(lesson.date(), ignored -> new ArrayList<>()).add(lesson);
            if (groupId.equals(lesson.groupId())) groupWeeks.merge(AcademicYearUtil.academicWeek(lesson.date(), year), 1, Integer::sum);
        }
        for (LocalDate date = first.with(java.time.temporal.TemporalAdjusters.nextOrSame(proposed.getDayOfWeek()));
             !date.isAfter(last); date = date.plusWeeks(1)) {
            if (AcademicYearUtil.isVacation(date) || !ScheduleOccurrence.occursOn(proposed, date, year)) continue;
            var lessons = days.getOrDefault(date, List.of());
            long groupDayCount = lessons.stream().filter(lesson -> groupId.equals(lesson.groupId())).count();
            if (groupDayCount >= GenerationGrid.MAX_GROUP_PAIRS_PER_DAY) {
                throw new IllegalStateException("У группы может быть не больше четырёх пар в день");
            }
            if (groupWeeks.getOrDefault(AcademicYearUtil.academicWeek(date, year), 0) >= CalendarSlotFinder.weekCap(load.getGroup())) {
                throw new IllegalStateException("Достигнут недельный лимит группы");
            }
            for (var other : lessons) {
                if (!ScheduleOccurrence.overlaps(proposed.getStartTime(), proposed.getEndTime(),
                        LocalTime.parse(other.startTime()), LocalTime.parse(other.endTime()))) continue;
                if (groupId.equals(other.groupId())) throw new IllegalStateException("У группы уже есть пара в это время");
                if (load.getTeacher().getId().equals(other.actualTeacherId())) throw new IllegalStateException("Преподаватель уже занят");
                if (proposed.getClassroom().trim().equalsIgnoreCase(other.classroom().trim())) throw new IllegalStateException("Аудитория уже занята");
            }
        }
    }

    // пары этой нагрузки которые совпадут с парами другого преподавателя если передать нагрузку
    public List<String> teacherSlotConflicts(TeacherLoad load, com.karyakina.schedule.domain.Teacher teacher) {
        var ownIds = scheduleRepository.findByTeacherLoadId(load.getId()).stream()
                .map(Schedule::getId).collect(java.util.stream.Collectors.toSet());
        if (ownIds.isEmpty()) return List.of();
        int year = load.getAcademicYear();
        var lessons = calendar.getRange(AcademicYearUtil.semesterStart(1, year),
                AcademicYearUtil.semesterEnd(2, year), year, null, null, false).lessons();
        var otherDates = lessons.stream().filter(l -> !ownIds.contains(l.scheduleId())
                && teacher.getId().equals(l.actualTeacherId())).collect(java.util.stream.Collectors.groupingBy(
                        com.karyakina.schedule.dto.MonthLessonDto::date));
        var conflicts = new java.util.LinkedHashSet<String>();
        for (var row : lessons) {
            if (!ownIds.contains(row.scheduleId()) || !row.status().equals("PLANNED")) continue;
            for (var other : otherDates.getOrDefault(row.date(), List.of())) {
                if (ScheduleOccurrence.overlaps(LocalTime.parse(row.startTime()), LocalTime.parse(row.endTime()),
                        LocalTime.parse(other.startTime()), LocalTime.parse(other.endTime()))) {
                    conflicts.add(row.date() + " " + row.startTime() + " (" + other.disciplineName() + ", " + other.groupName() + ")");
                }
            }
        }
        return List.copyOf(conflicts);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public Schedule createSchedule(Long teacherLoadId, DayOfWeek dayOfWeek, LocalTime startTime,
                                   LocalTime endTime, String classroom, Integer academicWeek, Integer academicYear) {
        return createSchedule(teacherLoadId, dayOfWeek, startTime, endTime, classroom, academicWeek, academicYear, null);
    }

    public static int semesterOfWeek(int academicWeek, int academicYear) {
        LocalDate monday = LocalDate.of(academicYear, 9, 1).with(DayOfWeek.MONDAY).plusWeeks(academicWeek - 1L);
        int sem = com.karyakina.schedule.util.AcademicYearUtil.semesterOfDate(monday.plusDays(4));
        if (sem == 0) sem = com.karyakina.schedule.util.AcademicYearUtil.semesterOfDate(monday.plusDays(14));
        return sem == 0 ? 2 : sem;
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public Schedule createSchedule(Long teacherLoadId, DayOfWeek dayOfWeek, LocalTime startTime,
                                   LocalTime endTime, String classroom, Integer academicWeek, Integer academicYear,
                                   Integer semester) {
        TeacherLoad load = loadRepository.findById(teacherLoadId)
                .orElseThrow(() -> new RuntimeException("TeacherLoad not found: " + teacherLoadId));
        if (!academicYear.equals(load.getAcademicYear())) throw new IllegalStateException("Нагрузка относится к другому учебному году");
        if (load.getTeacher() == null) {
            throw new IllegalStateException("У нагрузки «" + load.getDiscipline().getName() + "» ("
                    + load.getGroup().getName() + ") не назначен преподаватель (вакансия). "
                    + "Сначала назначьте его в «Управлении расписанием».");
        }

        if (semester == null) {
            semester = academicWeek != null ? AcademicYearUtil.semesterOfDate(ScheduleOccurrence.dateOf(academicYear, academicWeek, dayOfWeek))
                    : com.karyakina.schedule.util.AcademicYearUtil.getCurrentSemester();
        }

        Integer termHours = semester == 1 ? load.getFirstSemesterHours() : load.getSecondSemesterHours();
        Integer otherTermHours = semester == 1 ? load.getSecondSemesterHours() : load.getFirstSemesterHours();
        if (termHours != null && termHours == 0 && otherTermHours != null && otherTermHours > 0) {
            throw new IllegalStateException("Для этой нагрузки часы запланированы в другом семестре");
        }
        if (load.getHoursPerWeek() == null || load.getHoursPerWeek() <= 0) {
            int planned = load.getPlannedHours() != null ? load.getPlannedHours() : 0;
            int weekly = planned > 0
                    ? Math.max(1, (int) Math.round(planned / (double) LoadBalanceService.WEEKS_PER_YEAR))
                    : 0;
            load.setHoursPerWeek(weekly);
            loadRepository.save(load);
        }

        Schedule schedule = Schedule.builder()
                .teacherLoad(load)
                .dayOfWeek(dayOfWeek)
                .startTime(startTime)
                .endTime(endTime)
                .classroom(classroom)
                .academicWeek(academicWeek)
                .academicYear(academicYear)
                .semester(semester)
                .build();

        validateSlot(schedule, null);
        return scheduleRepository.save(schedule);
    }

    @Transactional
    public void deleteSchedule(Long id) {
        scheduleRepository.deleteById(id);
    }

    public record EditPlan(Schedule before, Schedule after, LocalDate effectiveDate, boolean split) {
        public String version() {
            return java.util.UUID.nameUUIDFromBytes((key(before) + "|" + key(after) + "|" + effectiveDate)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        }
        private String key(Schedule row) {
            return java.util.Arrays.asList(row.getId(), row.getDayOfWeek(), row.getStartTime(), row.getEndTime(),
                    row.getClassroom(), row.getAcademicWeek(), row.getSemester(), row.getActiveFromWeek(),
                    row.getActiveUntilWeek(), row.getTeacherLoad().getId(), row.getTeacherLoad().getTeacher().getId()).toString();
        }
    }

    public EditPlan previewEdit(Long id, DayOfWeek day, LocalTime start, LocalTime end, String room, Integer week) {
        Schedule old = scheduleRepository.findById(id).orElseThrow(() -> new IllegalStateException("Пара не найдена"));
        int year = old.getAcademicYear();
        LocalDate today = LocalDate.now(clock);
        LocalDate oldDate = old.getAcademicWeek() == null ? null :
                ScheduleOccurrence.dateOf(year, old.getAcademicWeek(), old.getDayOfWeek());
        int semester = old.getSemester() != null ? old.getSemester() : oldDate != null
                ? AcademicYearUtil.semesterOfDate(oldDate) : AcademicYearUtil.getCurrentSemester();
        LocalDate first = AcademicYearUtil.semesterStart(semester, year);
        LocalDate last = AcademicYearUtil.semesterEnd(semester, year);
        if (last.isBefore(today) || (oldDate != null && oldDate.atTime(old.getStartTime()).isBefore(java.time.LocalDateTime.now(clock)))) {
            throw new IllegalStateException("Прошедшие пары доступны только для просмотра");
        }
        LocalDate effective = first.isAfter(today) ? first : today.with(java.time.temporal.TemporalAdjusters.next(DayOfWeek.MONDAY));
        if (old.getActiveFromWeek() != null) {
            LocalDate lower = ScheduleOccurrence.dateOf(year, old.getActiveFromWeek(), DayOfWeek.MONDAY);
            if (lower.isAfter(effective)) effective = lower;
        }
        int firstWeek = AcademicYearUtil.academicWeek(effective, year);
        boolean split = oldDate == null && !first.isAfter(today)
                && (old.getActiveFromWeek() == null || old.getActiveFromWeek() < firstWeek);
        Schedule next = old.toBuilder().dayOfWeek(day).startTime(start).endTime(end).classroom(room.trim())
                .academicWeek(week).semester(semester).build();
        if (week != null) {
            LocalDate target = ScheduleOccurrence.dateOf(year, week, day);
            if (target.isBefore(first) || target.isAfter(last)) throw new IllegalStateException("Перенос между семестрами запрещён");
            if (target.atTime(start).isBefore(java.time.LocalDateTime.now(clock)) || (split && target.isBefore(effective))) {
                throw new IllegalStateException("Дата переноса должна быть в будущем периоде изменения");
            }
            if (old.getActiveFromWeek() != null && week < old.getActiveFromWeek()
                    || old.getActiveUntilWeek() != null && week > old.getActiveUntilWeek()) {
                throw new IllegalStateException("Неделя вне срока действия пары");
            }
            effective = target;
        } else {
            if (effective.isAfter(last) || old.getActiveUntilWeek() != null && firstWeek > old.getActiveUntilWeek()) {
                throw new IllegalStateException("В этом семестре больше нет доступных недель");
            }
            next.setActiveFromWeek(firstWeek);
        }
        if (split) next.setId(null);
        validateSlot(next, id);
        return new EditPlan(old, next, effective, split);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public Schedule updateSchedule(Long id, DayOfWeek day, LocalTime start, LocalTime end, String room, Integer week) {
        return updateSchedule(id, day, start, end, room, week, null);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public Schedule updateSchedule(Long id, DayOfWeek day, LocalTime start, LocalTime end, String room, Integer week, String version) {
        EditPlan plan = previewEdit(id, day, start, end, room, week);
        if (version != null && !plan.version().equals(version)) throw new IllegalStateException("Расписание изменилось. Повторите сравнение");
        Schedule old = plan.before();
        LocalDate boundary = plan.split() && week != null
                ? LocalDate.now(clock).with(java.time.temporal.TemporalAdjusters.next(DayOfWeek.MONDAY)) : plan.effectiveDate();
        lessonInstanceService.prepareTemplateEdit(id, boundary, plan.split());
        if (old.getSemester() == null && old.getAcademicWeek() == null && (!plan.split() || plan.after().getSemester() == 1)) {
            scheduleRepository.save(old.toBuilder().id(null).semester(3 - plan.after().getSemester()).build());
        }
        if (plan.split()) {
            old.setActiveUntilWeek(AcademicYearUtil.academicWeek(boundary, old.getAcademicYear()) - 1);
            scheduleRepository.save(old);
        }
        return scheduleRepository.save(plan.after());
    }

    public boolean isTeacherSickOnDate(Long teacherId, LocalDate date) {
        List<SickLeave> sickLeaves = sickLeaveRepository.findByTeacherIdAndDateRange(teacherId, date);
        return !sickLeaves.isEmpty();
    }

    // два списания сразу создавали одни и те же занятия поэтому по одному и каждый день в своей транзакции
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void autoDeductHours(Integer academicYear) {
        autoDeductHours(academicYear, null);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void autoDeductHours(Integer academicYear, Integer semester) {
        deductLock.lock();
        try {
            deductLocked(academicYear, semester);
        } finally {
            deductLock.unlock();
        }
    }

    private record SemesterRun(int academicYear, int semester) {
    }

    private void deductLocked(int academicYear, Integer semester) {
        var now = java.time.LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalDate from = AcademicYearUtil.semesterStart(semester == null ? 1 : semester, academicYear);
        LocalDate periodEnd = AcademicYearUtil.semesterEnd(semester == null ? 2 : semester, academicYear);
        LocalDate until = today.isBefore(periodEnd) ? today : periodEnd;
        if (until.isBefore(from)) return;

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        int confirmed = 0;
        int cancelled = 0;
        LocalDate retryFrom = null;
        var changesByTerm = unprocessedChanges.computeIfAbsent(academicYear, key -> new HashMap<>());
        for (LocalDate day = from; !day.isAfter(until); day = day.plusDays(1)) {
            if (AcademicYearUtil.isVacation(day) || !AcademicYearUtil.isWorkDay(day)) continue;
            LocalDate date = day;
            try {
                DayResult result = writeLock.runExclusive(() -> tx.execute(status -> deductDay(date, academicYear, now)));
                confirmed += result.confirmed();
                cancelled += result.cancelled();
                if (!result.changes().credited().isEmpty() || !result.changes().capped().isEmpty()) {
                    int term = AcademicYearUtil.semesterOfDate(date);
                    var changes = changesByTerm.computeIfAbsent(term, key -> new HourChanges());
                    changes.credited().addAll(result.changes().credited());
                    changes.capped().addAll(result.changes().capped());
                }
            } catch (RuntimeException e) {
                retryFrom = date;
                log.error("Автосписание за {} не выполнено", date, e);
                break;
            }
        }
        if (semester == null) {
            for (var entry : List.copyOf(changesByTerm.entrySet())) {
                var changes = entry.getValue();
                recalculation.afterAccounting(academicYear, entry.getKey(), changes.credited(), changes.capped());
                changesByTerm.remove(entry.getKey());
            }
            int activeSemester = AcademicYearUtil.semesterOfDate(today);
            var active = new SemesterRun(academicYear, activeSemester);
            if (activeSemester != 0 && academicYear == AcademicYearUtil.academicYearOf(today) && !checkedCompletedTerms.contains(active)) {
                recalculation.recheckCompleted(academicYear, activeSemester);
                checkedCompletedTerms.add(active);
            }
        }
        if (confirmed > 0 || cancelled > 0) {
            log.info("Автосписание (год {}, с {} по {}): вычитано пар {}, отменено {}", academicYear, from, until, confirmed, cancelled);
        }
        if (retryFrom != null) {
            throw new IllegalStateException("Автовычет прервался на дате " + retryFrom + ". Он продолжится при следующем запуске.");
        }
    }

    private record HourChanges(Set<Long> credited, Set<Long> capped) {
        HourChanges() {
            this(new HashSet<>(), new HashSet<>());
        }
    }

    private record DayResult(int confirmed, int cancelled, HourChanges changes) {
    }

    private DayResult deductDay(LocalDate date, Integer academicYear, java.time.LocalDateTime now) {
        var changes = new HourChanges();
        var slots = scheduleRepository.findByAcademicYearAndDayOfWeek(academicYear, date.getDayOfWeek());
        if (slots.isEmpty()) return new DayResult(0, 0, changes);
        var ended = lessonInstanceService.generateInstancesForDate(date, academicYear, slots).stream()
                .filter(li -> li.getSchedule() != null && li.getSchedule().getEndTime() != null)
                .filter(li -> LessonInstanceService.hasEnded(li, now))
                .filter(li -> li.getStatus() == LessonInstance.Status.PLANNED
                        || li.getStatus() == LessonInstance.Status.REPLACED && li.getConfirmedAt() == null)
                .sorted(Comparator.comparing(li -> li.getSchedule().getStartTime()))
                .toList();
        if (ended.isEmpty()) return new DayResult(0, 0, changes);

        var events = specialEventRepository.findByAcademicYearAndStartDateLessThanEqualAndEndDateGreaterThanEqual(academicYear, date, date);
        int confirmed = 0;
        int cancelled = 0;
        for (LessonInstance instance : ended) {
            if (instance.getStatus() == LessonInstance.Status.PLANNED) {
                SpecialEvent event = eventOn(events, instance, date);
                if (event != null) {
                    LessonInstance li = lessonInstanceService.cancelInstance(instance.getId(), event.getNote(), "system:auto-deduct");
                    li.setCancelledBySpecialEventId(event.getId());
                    cancelled++;
                    continue;
                }
                if (lessonInstanceService.isTeacherSickOnDate(instance.getOriginalTeacher().getId(), date)) {
                    lessonInstanceService.cancelInstance(instance.getId(),
                            "Преподаватель отсутствовал, замену не нашли", "system:auto-deduct");
                    cancelled++;
                    continue;
                }
            }

            var result = lessonInstanceService.confirmInstance(instance.getId(), "system:auto-deduct");
            Long loadId = instance.getSchedule().getTeacherLoad().getId();
            if (LessonInstanceService.isCredited(result)) {
                changes.credited().add(loadId);
                confirmed++;
            } else {
                changes.capped().add(loadId);
                cancelled++;
            }
        }
        return new DayResult(confirmed, cancelled, changes);
    }

    private static SpecialEvent eventOn(List<SpecialEvent> events, LessonInstance instance, LocalDate date) {
        TeacherLoad load = instance.getSchedule().getTeacherLoad();
        if (load == null || load.getGroup() == null) return null;
        Long groupId = load.getGroup().getId();
        for (SpecialEvent e : events) {
            if (e.getGroup() == null || !groupId.equals(e.getGroup().getId())) continue;
            if (date.isBefore(e.getStartDate()) || date.isAfter(e.getEndDate())) continue;
            if (e.getTeacherLoad() != null && e.getTeacherLoad().getId().equals(load.getId())) continue;
            return e;
        }
        return null;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void catchUpOnStartup() {
        if (!Scheduled.CRON_DISABLED.equals(autoDeductCron)) {
            taskScheduler.schedule(this::scheduledAutoDeduct, clock.instant());
        }
    }

    @Scheduled(cron = "${app.auto-deduct-cron:0 */5 6-23 * * *}")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void scheduledAutoDeduct() {
        // списание после сохранения ещё идёт значит оно и так всё засчитает
        if (!deductLock.tryLock()) {
            log.info("Автосписание уже идёт, плановый запуск пропущен");
            return;
        }
        try {
            log.info("Running scheduled auto-deduct hours...");
            deductLocked(AcademicYearUtil.academicYearOf(LocalDate.now(clock)), null);
            log.info("Auto-deduct completed successfully");
        } catch (Exception e) {
            log.error("Error during auto-deduct: {}", e.getMessage(), e);
        } finally {
            deductLock.unlock();
        }
    }
}

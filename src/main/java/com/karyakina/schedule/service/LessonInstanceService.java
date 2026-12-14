package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.*;
import com.karyakina.schedule.repository.*;
import com.karyakina.schedule.util.AcademicYearUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.WeekFields;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Slf4j
public class LessonInstanceService {

    private static final String RECALCULATION_CANCEL_REASON = "На оставшиеся часы семестра уже запланировано достаточно занятий";
    private static final String HOURS_COMPLETED_REASON = "Все часы по этой нагрузке за семестр уже зачтены";

    private final java.time.Clock clock;
    private final HourAccountingService accounting;
    private final NotificationService notifications;
    private final LessonInstanceRepository instanceRepository;
    private final ScheduleRepository scheduleRepository;
    private final TeacherLoadRepository loadRepository;
    private final MonthlyRecordRepository monthlyRecordRepository;
    private final SickLeaveRepository sickLeaveRepository;
    private final com.karyakina.schedule.repository.SubstitutionRequestRepository substitutionRequestRepository;

    public List<LessonInstance> findByDate(LocalDate date) {
        return instanceRepository.findByLessonDate(date);
    }

    public List<LessonInstance> findByTeacherAndRange(Long teacherId, LocalDate from, LocalDate to) {
        return instanceRepository.findByOriginalTeacherIdAndDateRange(teacherId, from, to);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public List<LessonInstance> generateInstancesForDate(LocalDate date, Integer academicYear) {
        return generateInstancesForDate(date, academicYear, scheduleRepository.findByAcademicYearAndDayOfWeek(academicYear, date.getDayOfWeek()));
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public List<LessonInstance> generateInstancesForDate(LocalDate date, Integer academicYear, List<Schedule> schedules) {
        if (com.karyakina.schedule.util.AcademicYearUtil.isVacation(date)) {
            return instanceRepository.findByLessonDateAndAcademicYear(date, academicYear);
        }
        int dateSemester = com.karyakina.schedule.util.AcademicYearUtil.semesterOfDate(date);
        int currentWeek = computeAcademicWeek(date, academicYear);
        Set<Long> existing = new HashSet<>(instanceRepository.findScheduleIdsByLessonDate(date));

        for (Schedule schedule : schedules) {
            if (schedule.getTeacherLoad() == null || schedule.getTeacherLoad().getTeacher() == null) continue;
            if (existing.contains(schedule.getId())) continue;
            if (!com.karyakina.schedule.util.ScheduleOccurrence.occursOn(schedule, date, currentWeek, dateSemester)) continue;

            int hours = HourAccountingService.pairHours(schedule);
            instanceRepository.insertPlannedIfAbsent(schedule.getId(), date, academicYear, hours,
                    schedule.getTeacherLoad().getId(), schedule.getTeacherLoad().getTeacher().getId());
        }
        return instanceRepository.findByLessonDateAndAcademicYear(date, academicYear);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void reassignPlannedLessons(Long loadId, Teacher replacement, LocalDateTime effective) {
        var planned = instanceRepository.findByTeacherLoadId(loadId).stream()
                .filter(i -> i.getStatus() == LessonInstance.Status.PLANNED
                        && !i.getLessonDate().atTime(i.getSchedule().getStartTime()).isBefore(effective)).toList();
        if (!planned.isEmpty() && substitutionRequestRepository.existsByLessonInstanceIdIn(
                planned.stream().map(LessonInstance::getId).toList())) {
            throw new IllegalArgumentException("Сначала завершите обработку заявок на замену по этой нагрузке");
        }
        for (var lesson : planned) {
            lesson.setOriginalTeacher(replacement);
            lesson.setActualTeacher(replacement);
        }
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void prepareTemplateEdit(Long scheduleId, LocalDate boundary, boolean keepHistory) {
        List<LessonInstance> affected = instanceRepository.findByScheduleIdIn(List.of(scheduleId)).stream()
                .filter(i -> !keepHistory || !i.getLessonDate().isBefore(boundary)).toList();
        for (LessonInstance instance : affected) {
            if (instance.getStatus() != LessonInstance.Status.PLANNED || instance.getClassroomOverride() != null) {
                throw new IllegalStateException("У пары есть запись в журнале или замена на " + instance.getLessonDate());
            }
        }
        if (!affected.isEmpty()) {
            var ids = affected.stream().map(LessonInstance::getId).toList();
            if (substitutionRequestRepository.existsByLessonInstanceIdIn(ids)) {
                throw new IllegalStateException("По паре уже опубликована заявка на замену");
            }
            instanceRepository.deleteAll(affected);
            instanceRepository.flush();
        }
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public LessonInstance confirmInstance(Long instanceId, String changedBy) {
        LessonInstance instance = instanceRepository.findById(instanceId)
                .orElseThrow(() -> new RuntimeException("Занятие не найдено: " + instanceId));

        if (isCredited(instance) || !hasEnded(instance, LocalDateTime.now(clock))) return instance;
        boolean replacement = instance.getStatus() == LessonInstance.Status.REPLACED;
        if (!replacement && instance.getStatus() != LessonInstance.Status.PLANNED) return instance;

        LocalDate date = instance.getLessonDate();
        TeacherLoad course = instance.getSchedule().getTeacherLoad();
        int remaining = accounting.remainingForCredit(course, AcademicYearUtil.semesterOfDate(date));
        if (instance.getDurationHours() > remaining) {
            return cancelBeyondPlan(instance, remaining, changedBy);
        }
        addHours(instance.getTeacherLoad(), instance.getDurationHours(), date,
                (replacement ? "Замена от " : "Подтверждена пара от ") + date, changedBy);
        if (!replacement) instance.setStatus(LessonInstance.Status.CONFIRMED);
        instance.setConfirmedAt(LocalDateTime.now(clock));
        return instanceRepository.save(instance);
    }

    private LessonInstance cancelBeyondPlan(LessonInstance instance, int remaining, String changedBy) {
        String reason = remaining == 0 ? "Часы по учебному плану уже зачтены"
                : "Остаток по учебному плану меньше длительности занятия";
        LessonInstance cancelled = cancelInstance(instance.getId(), reason, changedBy);
        cancelled.setRemovedByRecalculation(true);
        var schedule = instance.getSchedule();
        var load = schedule.getTeacherLoad();
        notifications.notifyTeacher(instance.getActualTeacher(), Notification.Type.SCHEDULE_CHANGED,
                "Снята лишняя пара", load.getDiscipline().getName() + " · " + load.getGroup().getName() + " · "
                        + instance.getLessonDate() + " " + schedule.getStartTime() + ". Причина — " + reason + ".", null, "/schedule", false);
        return cancelled;
    }

    public static boolean isCredited(LessonInstance li) {
        return li.getStatus() == LessonInstance.Status.CONFIRMED
                || (li.getStatus() == LessonInstance.Status.REPLACED && li.getConfirmedAt() != null);
    }

    public static boolean hasEnded(LessonInstance li, LocalDateTime now) {
        LocalDate date = li.getLessonDate();
        if (date.isBefore(now.toLocalDate())) return true;
        if (date.isAfter(now.toLocalDate())) return false;
        return li.getSchedule() != null && li.getSchedule().getEndTime() != null
                && !li.getSchedule().getEndTime().isAfter(now.toLocalTime());
    }

    public static boolean wasRemovedFromSchedule(LessonInstance instance) {
        return instance.getStatus() == LessonInstance.Status.CANCELLED
                && (Boolean.TRUE.equals(instance.getRemovedByRecalculation()) || RECALCULATION_CANCEL_REASON.equals(instance.getNote()));
    }

    public static String removalReason(boolean completed) {
        return completed ? HOURS_COMPLETED_REASON : RECALCULATION_CANCEL_REASON;
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public LessonInstance cancelOccurrence(Schedule schedule, LocalDate date, LessonInstance known, String reason, boolean hide) {
        var load = schedule.getTeacherLoad();
        LessonInstance instance = known == null ? LessonInstance.builder()
                .schedule(schedule).lessonDate(date).academicYear(schedule.getAcademicYear())
                .teacherLoad(load).originalTeacher(load.getTeacher()).actualTeacher(load.getTeacher())
                .durationHours(HourAccountingService.pairHours(schedule)).build() : known;
        return cancel(instance, reason, "system:recalculation", hide);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public LessonInstance cancelInstance(Long instanceId, String note, String changedBy) {
        LessonInstance instance = instanceRepository.findById(instanceId)
                .orElseThrow(() -> new RuntimeException("Занятие не найдено: " + instanceId));
        return cancel(instance, note, changedBy, null);
    }

    private LessonInstance cancel(LessonInstance instance, String note, String changedBy, Boolean removed) {
        if (isCredited(instance)) {
            subtractHours(instance.getTeacherLoad(), instance.getDurationHours(), instance.getLessonDate(),
                    "Отмена пары от " + instance.getLessonDate() + (note != null ? ": " + note : ""), changedBy);
        }
        instance.setStatus(LessonInstance.Status.CANCELLED);
        instance.setRemovedByRecalculation(removed);
        instance.setCancelledAt(LocalDateTime.now(clock));
        instance.setNote(note);
        return instanceRepository.save(instance);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public LessonInstance markIndependentWork(Long instanceId, String note, String changedBy) {
        LessonInstance instance = instanceRepository.findById(instanceId)
                .orElseThrow(() -> new RuntimeException("Занятие не найдено: " + instanceId));

        if (isCredited(instance)) {
            subtractHours(instance.getTeacherLoad(), instance.getDurationHours(), instance.getLessonDate(),
                    "Переведено в самостоятельную работу от " + instance.getLessonDate()
                            + (note != null ? ": " + note : ""), changedBy);
        }

        instance.setStatus(LessonInstance.Status.INDEPENDENT_WORK);
        instance.setCancelledAt(LocalDateTime.now());
        instance.setNote(note != null ? note : "Самостоятельная работа");
        return instanceRepository.save(instance);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public LessonInstance replaceInstance(Long instanceId, Teacher substitute, String note, String changedBy) {
        LessonInstance instance = instanceRepository.findById(instanceId)
                .orElseThrow(() -> new RuntimeException("Занятие не найдено: " + instanceId));

        TeacherLoad originalLoad = instance.getSchedule().getTeacherLoad();
        boolean ended = hasEnded(instance, LocalDateTime.now(clock));
        if (wasRemovedFromSchedule(instance)) {
            throw new IllegalArgumentException("Занятие уже снято при пересчёте учебного плана");
        }
        if (isCredited(instance)) {
            subtractHours(instance.getTeacherLoad(), instance.getDurationHours(), instance.getLessonDate(),
                    "Пара передана другому преподавателю (замена)", changedBy);
        } else {
            accounting.requireAdditionalCredit(originalLoad, AcademicYearUtil.semesterOfDate(instance.getLessonDate()),
                    instance.getDurationHours());
        }

        TeacherLoad substituteLoad = findOrCreateSubstituteLoad(substitute, originalLoad);

        instance.setTeacherLoad(substituteLoad);
        instance.setActualTeacher(substitute);
        instance.setStatus(LessonInstance.Status.REPLACED);
        instance.setNote(note);
        instance.setConfirmedAt(null);
        // заменяющему часы только когда пара прошла
        if (ended) {
            addHours(substituteLoad, instance.getDurationHours(), instance.getLessonDate(),
                    "Замена вместо " + instance.getOriginalTeacher().getFullName()
                            + " от " + instance.getLessonDate(), changedBy);
            instance.setConfirmedAt(LocalDateTime.now(clock));
        }
        return instanceRepository.save(instance);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public TeacherLoad findOrCreateSubstituteLoad(Teacher substitute, TeacherLoad originalLoad) {
        if (originalLoad.getTeacher() != null && originalLoad.getTeacher().getId().equals(substitute.getId())) {
            return originalLoad;
        }
        List<TeacherLoad> substituteLoads = loadRepository.findByTeacherIdAndAcademicYear(
                substitute.getId(), originalLoad.getAcademicYear());

        return substituteLoads.stream()
                .filter(l -> Boolean.TRUE.equals(l.getOverload())
                        && l.getDiscipline().getId().equals(originalLoad.getDiscipline().getId())
                        && l.getGroup().getId().equals(originalLoad.getGroup().getId()))
                .findFirst()
                .orElseGet(() -> {
                    TeacherLoad overloadLoad = TeacherLoad.builder()
                            .teacher(substitute)
                            .group(originalLoad.getGroup())
                            .discipline(originalLoad.getDiscipline())
                            .plannedHours(0)
                            .firstSemesterHours(0)
                            .secondSemesterHours(0)
                            .readHours(0)
                            .academicYear(originalLoad.getAcademicYear())
                            .tarification(originalLoad.getTarification())
                            .overload(true)
                            .build();
                    return loadRepository.save(overloadLoad);
                });
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void revertHoursBeforeScheduleDeletion(List<LessonInstance> instances) {
        Map<TeacherLoad, Map<Integer, Integer>> removed = new HashMap<>();
        for (LessonInstance instance : instances) {
            if (!isCredited(instance) || instance.getTeacherLoad() == null || instance.getDurationHours() == null) continue;
            removed.computeIfAbsent(instance.getTeacherLoad(), key -> new HashMap<>())
                    .merge(instance.getLessonDate().getMonthValue(), instance.getDurationHours(), Integer::sum);
        }
        removed.forEach((load, months) -> {
            int hours = months.values().stream().mapToInt(Integer::intValue).sum();
            load.setReadHours(Math.max(0, load.getReadHours() - hours));
            loadRepository.save(load);
            months.forEach((month, count) -> upsertMonthly(load, month, -count, "Массовое удаление занятий из расписания", "system:delete"));
        });
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void revertHoursBeforeDelete(LessonInstance instance, String reason) {
        if (instance.getTeacherLoad() == null || instance.getDurationHours() == null) return;
        if (isCredited(instance)) {
            subtractHours(instance.getTeacherLoad(), instance.getDurationHours(), instance.getLessonDate(),
                    reason, "system:delete");
        }
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public LessonInstance revertReplacement(Long instanceId, String note) {
        LessonInstance instance = instanceRepository.findById(instanceId)
                .orElseThrow(() -> new RuntimeException("Занятие не найдено: " + instanceId));
        if (instance.getStatus() != LessonInstance.Status.REPLACED) return instance;
        if (isCredited(instance)) {
            subtractHours(instance.getTeacherLoad(), instance.getDurationHours(), instance.getLessonDate(),
                    note, "system:revert");
        }
        instance.setTeacherLoad(instance.getSchedule().getTeacherLoad());
        instance.setActualTeacher(instance.getOriginalTeacher());
        instance.setStatus(LessonInstance.Status.PLANNED);
        instance.setConfirmedAt(null);
        instance.setNote(null);
        return instanceRepository.save(instance);
    }

    public boolean isTeacherSickOnDate(Long teacherId, LocalDate date) {
        return !sickLeaveRepository.findByTeacherIdAndDateRange(teacherId, date).isEmpty();
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void correctReadHours(TeacherLoad load, int newReadHours, String changedBy) {
        LocalDate today = LocalDate.now(clock);
        int delta = newReadHours - (load.getReadHours() == null ? 0 : load.getReadHours());
        if (delta == 0) return;
        accounting.requireStartedMonth(load, today.getMonthValue(), delta);
        accounting.requireAdditionalCredit(load, AcademicYearUtil.semesterOfMonth(today.getMonthValue()), delta);
        load.setReadHours(Math.max(0, newReadHours));
        loadRepository.save(load);
        upsertMonthly(load, today.getMonthValue(), delta, "Ручная корректировка вычитанных часов", changedBy);
    }

    private void addHours(TeacherLoad load, int hours, LocalDate date, String note, String changedBy) {
        load.setReadHours(load.getReadHours() + hours);
        loadRepository.save(load);
        upsertMonthly(load, date.getMonthValue(), hours, note, changedBy);
    }

    private void subtractHours(TeacherLoad load, int hours, LocalDate date, String note, String changedBy) {
        load.setReadHours(Math.max(0, load.getReadHours() - hours));
        loadRepository.save(load);
        upsertMonthly(load, date.getMonthValue(), -hours, note, changedBy);
    }

    private void upsertMonthly(TeacherLoad load, int month, int deltaHours, String note, String changedBy) {
        List<MonthlyRecord> existing = monthlyRecordRepository.findByTeacherLoadId(load.getId());
        MonthlyRecord base = existing.stream()
                .filter(r -> r.getMonth().equals(month) && r.getYear().equals(load.getAcademicYear()))
                .findFirst()
                .orElse(null);

        if (base == null) {
            monthlyRecordRepository.save(MonthlyRecord.builder()
                    .teacherLoad(load)
                    .month(month)
                    .year(load.getAcademicYear())
                    .hours(0)
                    .conductedHours(Math.max(0, deltaHours))
                    .note(note)
                    .changedBy(changedBy)
                    .build());
        } else {
            int current = base.getConductedHours() != null ? base.getConductedHours() : 0;
            base.setConductedHours(Math.max(0, current + deltaHours));
            if (note != null && !note.isBlank()) {
                base.setNote(note);
            }
            if (changedBy != null) {
                base.setChangedBy(changedBy);
            }
            monthlyRecordRepository.save(base);
        }
    }

    public int computeAcademicWeek(LocalDate date, Integer academicYear) {
        return com.karyakina.schedule.util.AcademicYearUtil.academicWeek(date, academicYear);
    }
}

package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.LessonInstance;
import com.karyakina.schedule.domain.Notification;
import com.karyakina.schedule.domain.Schedule;
import com.karyakina.schedule.domain.StudyGroup;
import com.karyakina.schedule.domain.TeacherLoad;
import com.karyakina.schedule.domain.UnresolvedReschedule;
import com.karyakina.schedule.repository.LessonInstanceRepository;
import com.karyakina.schedule.repository.ScheduleRepository;
import com.karyakina.schedule.repository.StudyGroupRepository;
import com.karyakina.schedule.repository.UnresolvedRescheduleRepository;
import com.karyakina.schedule.service.generator.GenerationGrid;
import com.karyakina.schedule.util.AcademicYearUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class GroupWindowService {

    private final CalendarSlotFinder slotFinder;
    private final ScheduleRepository schedules;
    private final StudyGroupRepository groups;
    private final LessonInstanceRepository instances;
    private final UnresolvedRescheduleRepository unresolved;
    private final LessonInstanceService journal;
    private final MonthlyRecordService monthlyRecords;
    private final NotificationService notifications;
    private final Clock clock;

    public record Outcome(int shiftedInDay, int queued, List<String> warnings) {
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public Outcome normalizeSemester(int year, int semester) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate start = AcademicYearUtil.semesterStart(semester, year);
        if (start.isBefore(now.toLocalDate())) start = now.toLocalDate();
        LocalDate end = AcademicYearUtil.semesterEnd(semester, year);
        if (start.isAfter(end)) return new Outcome(0, 0, List.of());
        var calendar = slotFinder.open(year, start, end);
        return repair(calendar, calendar.groupDates(start, end), year, null,
                "Проверка дневного лимита и окон у группы.", now, Set.of());
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public Outcome closeWindows(Map<Long, ? extends Set<LocalDate>> holes, int year, Long sickLeaveId, String reason) {
        return repairSelectedDays(holes, year, sickLeaveId, reason, Set.of());
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public Outcome enforcePublicationLimit(Map<Long, Set<LocalDate>> days, int year, Set<Long> addedSchedules) {
        return repairSelectedDays(days, year, null, "Проверка дневного лимита при публикации.", addedSchedules);
    }

    private Outcome repairSelectedDays(Map<Long, ? extends Set<LocalDate>> holes, int year, Long sickLeaveId,
                                       String reason, Set<Long> addedSchedules) {
        LocalDateTime now = LocalDateTime.now(clock);
        var dates = holes.values().stream().flatMap(Set::stream).filter(date -> !date.isBefore(now.toLocalDate())).sorted().toList();
        if (dates.isEmpty()) return new Outcome(0, 0, List.of());
        var calendar = slotFinder.open(year, dates.getFirst(), dates.getLast());
        return repair(calendar, holes, year, sickLeaveId, reason, now, addedSchedules);
    }

    private Outcome repair(CalendarSlotFinder.Calendar calendar, Map<Long, ? extends Set<LocalDate>> days,
                           int year, Long sickLeaveId, String reason, LocalDateTime now, Set<Long> addedSchedules) {
        List<String> warnings = new ArrayList<>();
        Set<Long> affectedLoads = new HashSet<>();
        int shifted = 0;
        int queued = 0;
        for (StudyGroup group : groups.findAllById(days.keySet())) {
            int lunch = calendar.lunchSlots(group);
            for (LocalDate day : days.get(group.getId())) {
                if (day.isBefore(now.toLocalDate()) || calendar.isGroupBlocked(group.getId(), day)) continue;
                while (true) {
                    var pairs = calendar.pairsOfGroup(group.getId(), day);
                    int occupied = CalendarSlotFinder.Calendar.pairMask(pairs);
                    int gaps = GenerationGrid.windows(occupied, lunch);
                    boolean overLimit = calendar.groupDayCount(group.getId(), day) > GenerationGrid.MAX_GROUP_PAIRS_PER_DAY;
                    if (!overLimit && (gaps == 0 || !addedSchedules.isEmpty())) break;

                    int gap = Integer.numberOfTrailingZeros(gaps);
                    if (!overLimit && !day.atTime(GenerationGrid.start(gap)).isAfter(now)) break;
                    List<Schedule> future = calendar.groupOccurrences(group.getId(), day).stream()
                            .map(occurrence -> occurrence.scheduleId).filter(java.util.Objects::nonNull).distinct()
                            .filter(id -> addedSchedules.isEmpty() || addedSchedules.contains(id))
                            .map(schedules::findById).flatMap(java.util.Optional::stream)
                            .filter(schedule -> day.atTime(schedule.getStartTime()).isAfter(now))
                            .sorted(Comparator.comparing(Schedule::getStartTime).reversed()).toList();

                    if (!overLimit && shiftIntoGap(calendar, future, day, gap, occupied, lunch, year, sickLeaveId, reason, affectedLoads)) {
                        shifted++;
                        continue;
                    }
                    String cause = overLimit ? "У группы больше четырёх пар в день." : "Нужно освободить группу от окна.";
                    if (overLimit && returnToQueue(calendar, future, day, occupied, lunch, year, sickLeaveId, cause, affectedLoads)) {
                        queued++;
                        continue;
                    }
                    warnings.add(group.getName() + " · " + day + ". "
                            + (overLimit ? cause : "Осталось окно на " + (gap + 1) + "-й паре: сдвинуть занятие не получилось."));
                    break;
                }
            }
        }
        affectedLoads.forEach(monthlyRecords::recalculateHoursForLoad);
        return new Outcome(shifted, queued, List.copyOf(warnings));
    }

    private boolean shiftIntoGap(CalendarSlotFinder.Calendar calendar, List<Schedule> future, LocalDate day, int gap,
                                 int occupied, int lunch, int year, Long sickLeaveId, String reason, Set<Long> affectedLoads) {
        int windows = Integer.bitCount(GenerationGrid.windows(occupied, lunch));
        for (Schedule source : future) {
            int sourceSlots = GenerationGrid.slotsBetween(source.getStartTime(), source.getEndTime());
            if (Integer.bitCount(sourceSlots) != 1
                    || Integer.bitCount(GenerationGrid.windows((occupied & ~sourceSlots) | (1 << gap), lunch)) >= windows) continue;
            var load = source.getTeacherLoad();
            var teacher = load.getTeacher();
            if (teacher == null || calendar.isTeacherBusy(teacher.getId(), day, gap)
                    || calendar.isTeacherAbsent(teacher.getId(), day) || !calendar.fitsAvailability(teacher, day, gap)) continue;
            var instance = instances.findByScheduleIdAndLessonDate(source.getId(), day).orElse(null);
            if (instance != null && instance.getStatus() != LessonInstance.Status.PLANNED) continue;
            int hours = instance == null ? HourAccountingService.pairHours(source) : instance.getDurationHours();
            if (hours > 2) continue;
            int students = load.getGroup().getStudentCount() == null ? 0 : load.getGroup().getStudentCount();
            String room = calendar.freeRoom(source.getClassroom(), day, gap, students, load.getDiscipline().getName());
            if (room == null) continue;
            int week = AcademicYearUtil.academicWeek(day, year);
            String note = "Сдвиг занятия, чтобы закрыть окно у группы. " + reason;
            cancel(source, day, instance, sickLeaveId, note);
            var shifted = schedules.save(source.toBuilder().id(null).academicWeek(week).activeFromWeek(null).activeUntilWeek(null)
                    .semester(AcademicYearUtil.semesterOfDate(day)).startTime(GenerationGrid.start(gap))
                    .endTime(GenerationGrid.endForHours(gap, hours)).classroom(room).rescheduledFromDate(day)
                    .rescheduledReason(note).sickLeaveId(sickLeaveId == null ? source.getSickLeaveId() : sickLeaveId).build());
            calendar.release(source.getId(), day);
            calendar.occupy(new CalendarSlotFinder.Slot(day, gap, room, week, false), load, teacher.getId(), shifted.getId());
            affectedLoads.add(load.getId());
            notify(load, "Пара сдвинута", day + " · " + source.getStartTime() + " → " + shifted.getStartTime()
                    + ", ауд. " + room + ". Причина — " + note, null);
            return true;
        }
        return false;
    }

    private boolean returnToQueue(CalendarSlotFinder.Calendar calendar, List<Schedule> future, LocalDate day, int occupied,
                                  int lunch, int year, Long sickLeaveId, String cause, Set<Long> affectedLoads) {
        var candidates = future.stream().sorted(Comparator.comparingInt(source -> {
            int remaining = occupied & ~GenerationGrid.slotsBetween(source.getStartTime(), source.getEndTime());
            return Integer.bitCount(GenerationGrid.windows(remaining, lunch));
        })).toList();
        for (Schedule source : candidates) {
            var load = source.getTeacherLoad();
            if (load.getTeacher() == null) continue;
            var instance = instances.findByScheduleIdAndLessonDate(source.getId(), day).orElse(null);
            if (instance != null && LessonInstanceService.isCredited(instance)) continue;
            String note = cause + " Занятие возвращено в очередь пересчёта.";
            var cancelled = cancel(source, day, instance, sickLeaveId, note);
            unresolved.save(UnresolvedReschedule.builder().academicYear(year).semester(AcademicYearUtil.semesterOfDate(day))
                    .teacherLoadId(load.getId()).groupId(load.getGroup().getId()).groupName(load.getGroup().getName())
                    .disciplineName(load.getDiscipline().getName()).teacherName(load.getTeacher().getFullName())
                    .hours(cancelled.getDurationHours()).specialEventId(source.getSpecialEventId())
                    .originalDate(source.getRescheduledFromDate() == null ? day : source.getRescheduledFromDate())
                    .originalStartTime(source.getStartTime()).reason(HoursRecalculationService.UNRESOLVED_PREFIX + note).build());
            calendar.release(source.getId(), day);
            affectedLoads.add(load.getId());
            notify(load, "Занятие в очереди на перенос", day + " · " + source.getStartTime() + ". Причина — " + note, cancelled);
            return true;
        }
        return false;
    }

    private LessonInstance cancel(Schedule source, LocalDate day, LessonInstance instance, Long sickLeaveId, String note) {
        var cancelled = journal.cancelOccurrence(source, day, instance, note, true);
        if (sickLeaveId != null) cancelled.setCancelledBySickLeaveId(sickLeaveId);
        return cancelled;
    }

    private void notify(TeacherLoad load, String title, String detail, LessonInstance cancelled) {
        String message = load.getDiscipline().getName() + " · " + load.getGroup().getName() + " · " + detail;
        notifications.notifyTeacher(load.getTeacher(), Notification.Type.SCHEDULE_CHANGED, title, message, null, "/schedule", false);
        if (cancelled != null && !cancelled.getActualTeacher().getId().equals(load.getTeacher().getId())) {
            notifications.notifyTeacher(cancelled.getActualTeacher(), Notification.Type.SCHEDULE_CHANGED, title, message, null, "/schedule", false);
        }
    }
}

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
import com.karyakina.schedule.service.generator.GroupLoadBalance;
import com.karyakina.schedule.util.AcademicYearUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toMap;

@Service
@RequiredArgsConstructor
public class GroupWindowService {

    private static final String BALANCE_REASON = "Выравнивание нагрузки группы в семестре";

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

    public record BalanceOutcome(int moved, List<String> warnings) {
    }

    private record MoveTarget(LocalDate date, int count, double cost) {
    }

    private record MovablePair(Schedule schedule, LessonInstance instance, CalendarSlotFinder.Slot original, int hours) {
        TeacherLoad load() {
            return schedule.getTeacherLoad();
        }
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public BalanceOutcome balanceSemester(int year, int semester, Set<Long> groupIds, boolean dryRun) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate semesterStart = AcademicYearUtil.semesterStart(semester, year);
        LocalDate start = now.toLocalDate().isAfter(semesterStart) ? now.toLocalDate() : semesterStart;
        LocalDate end = AcademicYearUtil.semesterEnd(semester, year);
        if (start.isAfter(end)) return new BalanceOutcome(0, List.of());
        var calendar = slotFinder.open(year, start, end);
        Set<Long> scheduledGroups = new HashSet<>(calendar.groupDates(start, end).keySet());
        if (!groupIds.isEmpty()) scheduledGroups.retainAll(groupIds);
        var allSchedules = schedules.findByAcademicYear(year).stream().collect(toMap(Schedule::getId, row -> row));
        var dailyInstances = instances.findByLessonDateBetween(start, end).stream()
                .collect(groupingBy(LessonInstance::getLessonDate, toMap(instance -> instance.getSchedule().getId(), instance -> instance)));

        int moved = 0;
        List<String> warnings = new ArrayList<>();
        Set<Long> affectedLoads = new HashSet<>();
        for (StudyGroup group : groups.findAllById(scheduledGroups)) {
            var days = start.datesUntil(end.plusDays(1)).filter(AcademicYearUtil::isWorkDay)
                    .filter(day -> !AcademicYearUtil.isVacation(day) && !calendar.isGroupBlocked(group.getId(), day)).toList();
            Map<LocalDate, Integer> teachingDays = new HashMap<>();
            TreeMap<LocalDate, Integer> weekPairs = new TreeMap<>();
            Map<LocalDate, Integer> dayPairs = new HashMap<>();
            for (LocalDate day : days) {
                LocalDate week = day.with(DayOfWeek.MONDAY);
                dayPairs.put(day, calendar.groupDayCount(group.getId(), day));
                weekPairs.computeIfAbsent(week, key -> calendar.groupWeekCount(group.getId(), key));
                teachingDays.computeIfAbsent(week, key -> (int) key.datesUntil(key.plusDays(GenerationGrid.days()))
                        .filter(date -> !date.isBefore(semesterStart) && !date.isAfter(end))
                        .filter(date -> !AcademicYearUtil.isVacation(date) && !calendar.isGroupBlocked(group.getId(), date))
                        .count());
            }

            boolean shifted;
            do {
                shifted = false;
                var sources = days.stream().filter(day -> dayPairs.get(day) > 0)
                        .sorted(Comparator.<LocalDate>comparingInt(dayPairs::get).reversed()).toList();
                for (LocalDate source : sources) {
                    var choices = balanceTargets(source, days, dayPairs, weekPairs, teachingDays);
                    if (choices.isEmpty()) continue;
                    var movable = movablePairs(calendar, group.getId(), source, allSchedules,
                            dailyInstances.getOrDefault(source, Map.of()), now);
                    if (movable.isEmpty()) continue;
                    for (MoveTarget target : choices) {
                        if (!tryBalanceMove(calendar, movable, target, semester, dryRun, affectedLoads)) continue;
                        LocalDate sourceWeek = source.with(DayOfWeek.MONDAY);
                        LocalDate targetWeek = target.date().with(DayOfWeek.MONDAY);
                        dayPairs.merge(source, -target.count(), Integer::sum);
                        dayPairs.merge(target.date(), target.count(), Integer::sum);
                        weekPairs.merge(sourceWeek, -target.count(), Integer::sum);
                        weekPairs.merge(targetWeek, target.count(), Integer::sum);
                        moved += target.count();
                        shifted = true;
                        break;
                    }
                }
            } while (shifted);

            long singleDays = days.stream().filter(day -> dayPairs.get(day) == 1
                    && calendar.pairsOfGroup(group.getId(), day).stream().anyMatch(pair -> day.atTime(GenerationGrid.start(pair)).isAfter(now)))
                    .count();
            if (singleDays > 0) {
                warnings.add(group.getName() + ": дней с одной парой — " + singleDays
                        + ". Не удалось объединить занятия с учётом доступности и закреплённых дат.");
            }
        }
        affectedLoads.forEach(monthlyRecords::recalculateHoursForLoad);
        return new BalanceOutcome(moved, List.copyOf(warnings));
    }

    private List<MoveTarget> balanceTargets(LocalDate source, List<LocalDate> days, Map<LocalDate, Integer> dayPairs,
                                            TreeMap<LocalDate, Integer> weekPairs, Map<LocalDate, Integer> teachingDays) {
        int sourceCount = dayPairs.get(source);
        if (sourceCount == 0 || sourceCount > GenerationGrid.MAX_GROUP_PAIRS_PER_DAY) return List.of();

        LocalDate sourceWeek = source.with(DayOfWeek.MONDAY);
        LocalDate firstWeek = weekPairs.firstKey();
        LocalDate lastWeek = weekPairs.lastKey();
        long horizon = ChronoUnit.WEEKS.between(firstWeek, lastWeek) + 1;
        var activeWeeks = new TreeSet<>(weekPairs.keySet());
        activeWeeks.removeIf(week -> weekPairs.get(week) == 0);
        List<MoveTarget> choices = new ArrayList<>();
        for (LocalDate target : days) {
            if (target.equals(source)) continue;
            int targetCount = dayPairs.get(target);
            int count = targetCount == 0 ? (sourceCount == 4 ? 2 : sourceCount) : 1;
            if ((targetCount == 0 && count < 2) || sourceCount - count == 1
                    || targetCount + count > GenerationGrid.MAX_GROUP_PAIRS_PER_DAY) continue;
            LocalDate targetWeek = target.with(DayOfWeek.MONDAY);
            double weekCost = 0;
            double spacing = 0;
            if (!sourceWeek.equals(targetWeek)) {
                int sourceWeekPairs = weekPairs.get(sourceWeek);
                int targetWeekPairs = weekPairs.get(targetWeek);
                weekCost = count * ((2.0 * targetWeekPairs + count) / teachingDays.get(targetWeek)
                        - (2.0 * sourceWeekPairs - count) / teachingDays.get(sourceWeek));
                boolean emptiesWeek = sourceWeekPairs == count;
                if (emptiesWeek) {
                    spacing += GroupLoadBalance.weekGap(sourceWeek, activeWeeks, firstWeek, lastWeek);
                    activeWeeks.remove(sourceWeek);
                }
                if (targetWeekPairs == 0) spacing -= GroupLoadBalance.weekGap(targetWeek, activeWeeks, firstWeek, lastWeek);
                if (emptiesWeek) activeWeeks.add(sourceWeek);
            }
            double cost = GroupLoadBalance.dayChange(sourceCount, -count)
                    + GroupLoadBalance.dayChange(targetCount, count) + 3 * weekCost + spacing / horizon;
            if (cost < -0.01) choices.add(new MoveTarget(target, count, cost));
        }
        choices.sort(Comparator.comparingDouble(MoveTarget::cost)
                .thenComparingLong(choice -> Math.abs(ChronoUnit.DAYS.between(source, choice.date())))
                .thenComparing(MoveTarget::date));
        return choices;
    }

    private List<MovablePair> movablePairs(CalendarSlotFinder.Calendar calendar, Long groupId, LocalDate day,
                                          Map<Long, Schedule> allSchedules, Map<Long, LessonInstance> dailyInstances,
                                          LocalDateTime now) {
        var movable = new ArrayList<MovablePair>();
        var candidates = calendar.groupOccurrences(groupId, day).stream()
                .map(occ -> allSchedules.get(occ.scheduleId)).filter(java.util.Objects::nonNull).distinct()
                .filter(row -> row.getSpecialEventId() == null && row.getSickLeaveId() == null)
                .filter(row -> row.getAcademicWeek() == null || HoursRecalculationService.ADDED_REASON.equals(row.getRescheduledReason())
                        || BALANCE_REASON.equals(row.getRescheduledReason()))
                .filter(row -> day.atTime(row.getStartTime()).isAfter(now))
                .sorted(Comparator.comparing(Schedule::getStartTime)).toList();
        for (Schedule row : candidates) {
            var teacher = row.getTeacherLoad().getTeacher();
            if (teacher == null || calendar.isTeacherAbsent(teacher.getId(), day)) continue;
            int mask = GenerationGrid.slotsBetween(row.getStartTime(), row.getEndTime());
            if (Integer.bitCount(mask) != 1) continue;
            var instance = dailyInstances.get(row.getId());
            if (instance != null && (instance.getStatus() != LessonInstance.Status.PLANNED || instance.getClassroomOverride() != null
                    || !teacher.getId().equals(instance.getActualTeacher().getId()))) continue;
            int hours = instance == null ? HourAccountingService.pairHours(row) : instance.getDurationHours();
            if (hours < 1 || hours > 2) continue;
            var original = new CalendarSlotFinder.Slot(day, Integer.numberOfTrailingZeros(mask), row.getClassroom(),
                    AcademicYearUtil.academicWeek(day, row.getAcademicYear()), false);
            movable.add(new MovablePair(row, instance, original, hours));
        }
        return movable;
    }

    private boolean tryBalanceMove(CalendarSlotFinder.Calendar calendar, List<MovablePair> movable, MoveTarget target,
                                   int semester, boolean dryRun, Set<Long> affectedLoads) {
        if (movable.size() < target.count()) return false;
        if (target.count() == 1) {
            return movable.stream().anyMatch(pair -> shiftForBalance(calendar, List.of(pair), target.date(), semester, dryRun, affectedLoads));
        }
        if (movable.size() == target.count()) {
            return shiftForBalance(calendar, movable, target.date(), semester, dryRun, affectedLoads);
        }
        for (int first = 0; first < movable.size() - 1; first++) {
            for (int next = first + 1; next < movable.size(); next++) {
                if (shiftForBalance(calendar, List.of(movable.get(first), movable.get(next)), target.date(), semester, dryRun, affectedLoads)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean shiftForBalance(CalendarSlotFinder.Calendar calendar, List<MovablePair> moving, LocalDate target,
                                    int semester, boolean dryRun, Set<Long> affectedLoads) {
        MovablePair first = moving.getFirst();
        LocalDate source = first.original().date();
        Long groupId = first.load().getGroup().getId();
        int oldSlots = CalendarSlotFinder.Calendar.pairMask(calendar.pairsOfGroup(groupId, source));
        int lunch = calendar.lunchSlots(first.load().getGroup());
        int newSlots = oldSlots;
        for (MovablePair pair : moving) newSlots &= ~(1 << pair.original().pairIdx());
        if ((GenerationGrid.windows(newSlots, lunch) & ~GenerationGrid.windows(oldSlots, lunch)) != 0) return false;

        moving.forEach(pair -> calendar.release(pair.schedule().getId(), source));
        List<CalendarSlotFinder.Slot> destinations = new ArrayList<>();
        List<Long> temporaryIds = new ArrayList<>();
        for (MovablePair pair : moving) {
            Long teacherId = pair.load().getTeacher().getId();
            var outcome = calendar.find(new CalendarSlotFinder.Request(pair.load(), teacherId, target, target, semester,
                    pair.original().room(), pair.original().pairIdx(), 2));
            if (!outcome.found() || outcome.slot().createsWindow()) break;
            destinations.add(outcome.slot());
            temporaryIds.add(calendar.occupyTemporarily(outcome.slot(), pair.load(), teacherId));
        }
        if (dryRun && destinations.size() == moving.size()) return true;
        temporaryIds.forEach(id -> calendar.release(id, target));
        moving.forEach(pair -> calendar.occupy(pair.original(), pair.load(), pair.load().getTeacher().getId(), pair.schedule().getId()));
        if (destinations.size() != moving.size()) return false;
        for (int i = 0; i < moving.size(); i++) {
            var pair = moving.get(i);
            shift(calendar, pair.schedule(), pair.instance(), source, destinations.get(i), pair.hours(),
                    null, BALANCE_REASON, affectedLoads);
        }
        return true;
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
            shift(calendar, source, instance, day, new CalendarSlotFinder.Slot(day, gap, room, week, false), hours,
                    sickLeaveId, note, affectedLoads);
            return true;
        }
        return false;
    }

    private void shift(CalendarSlotFinder.Calendar calendar, Schedule source, LessonInstance instance,
                       LocalDate day, CalendarSlotFinder.Slot destination, int hours, Long sickLeaveId,
                       String note, Set<Long> affectedLoads) {
        cancel(source, day, instance, sickLeaveId, note);
        var shifted = schedules.save(source.toBuilder().id(null).academicWeek(destination.week()).activeFromWeek(null).activeUntilWeek(null)
                .dayOfWeek(destination.date().getDayOfWeek()).semester(AcademicYearUtil.semesterOfDate(destination.date()))
                .startTime(GenerationGrid.start(destination.pairIdx())).endTime(GenerationGrid.endForHours(destination.pairIdx(), hours))
                .classroom(destination.room()).rescheduledFromDate(day).rescheduledReason(note)
                .sickLeaveId(sickLeaveId == null ? source.getSickLeaveId() : sickLeaveId).build());
        var load = source.getTeacherLoad();
        calendar.release(source.getId(), day);
        calendar.occupy(destination, load, load.getTeacher().getId(), shifted.getId());
        affectedLoads.add(load.getId());
        notify(load, "Пара сдвинута", day + " " + source.getStartTime() + " → " + destination.date() + " " + shifted.getStartTime()
                + ", ауд. " + destination.room() + ". Причина — " + note, null);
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

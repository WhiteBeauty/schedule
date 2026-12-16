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
    private static final String QUEUE_REASON = "Освобождено время для занятия из очереди";
    private static final int MAX_SLOT_REPAIR_ATTEMPTS = 24;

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
        return normalizeSemester(year, semester, Set.of());
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public Outcome normalizeSemester(int year, int semester, Set<Long> groupIds) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate start = AcademicYearUtil.semesterStart(semester, year);
        if (start.isBefore(now.toLocalDate())) start = now.toLocalDate();
        LocalDate end = AcademicYearUtil.semesterEnd(semester, year);
        if (start.isAfter(end)) return new Outcome(0, 0, List.of());
        var calendar = slotFinder.open(year, start, end);
        var dates = calendar.groupDates(start, end);
        if (!groupIds.isEmpty()) dates.keySet().retainAll(groupIds);
        return repair(calendar, dates, year, null, "Проверка дневного лимита и окон у группы.", now, Set.of());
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
                        if (!tryBalanceMove(calendar, movable, target, semester, false, dryRun, affectedLoads)) continue;
                        recordMove(source, target, dayPairs, weekPairs);
                        moved += target.count();
                        shifted = true;
                        break;
                    }
                }
            } while (shifted);

            int lunch = calendar.lunchSlots(group);
            for (LocalDate day : days) {
                int occupied = CalendarSlotFinder.Calendar.pairMask(calendar.pairsOfGroup(group.getId(), day));
                if (GenerationGrid.windows(occupied, lunch) == 0) continue;
                var movable = movablePairs(calendar, group.getId(), day, allSchedules, dailyInstances.getOrDefault(day, Map.of()), now);
                if (movable.isEmpty()) continue;
                int compacted = repackDay(calendar, movable, day, semester, occupied, lunch, dryRun, affectedLoads);
                if (compacted > 0) {
                    moved += compacted;
                    continue;
                }
                for (MoveTarget target : windowRepairTargets(day, days, dayPairs, weekPairs)) {
                    if (!tryBalanceMove(calendar, movable, target, semester, true, dryRun, affectedLoads)) continue;
                    recordMove(day, target, dayPairs, weekPairs);
                    moved += target.count();
                    break;
                }
            }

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

    private static void recordMove(LocalDate source, MoveTarget target, Map<LocalDate, Integer> dayPairs,
                                   Map<LocalDate, Integer> weekPairs) {
        dayPairs.merge(source, -target.count(), Integer::sum);
        dayPairs.merge(target.date(), target.count(), Integer::sum);
        weekPairs.merge(source.with(DayOfWeek.MONDAY), -target.count(), Integer::sum);
        weekPairs.merge(target.date().with(DayOfWeek.MONDAY), target.count(), Integer::sum);
    }

    private List<MoveTarget> windowRepairTargets(LocalDate source, List<LocalDate> days,
                                                 Map<LocalDate, Integer> dayPairs, Map<LocalDate, Integer> weekPairs) {
        int sourceCount = dayPairs.get(source);
        if (sourceCount < 2 || sourceCount > GenerationGrid.MAX_GROUP_PAIRS_PER_DAY) return List.of();
        int count = sourceCount == 2 ? 2 : 1;
        var sourceWeek = source.with(DayOfWeek.MONDAY);
        List<MoveTarget> choices = new ArrayList<>();
        for (LocalDate target : days) {
            if (source.equals(target)) continue;
            int destinationCount = dayPairs.get(target) + count;
            if (destinationCount < 2 || destinationCount > GenerationGrid.MAX_GROUP_PAIRS_PER_DAY) continue;
            var targetWeek = target.with(DayOfWeek.MONDAY);
            if (!sourceWeek.equals(targetWeek) && weekPairs.get(sourceWeek) - count < weekPairs.get(targetWeek)) continue;
            int imbalance = GroupLoadBalance.dayChange(sourceCount, -count)
                    + GroupLoadBalance.dayChange(dayPairs.get(target), count);
            choices.add(new MoveTarget(target, count, imbalance));
        }
        choices.sort(Comparator.<MoveTarget, Boolean>comparing(choice -> !sourceWeek.equals(choice.date().with(DayOfWeek.MONDAY)))
                .thenComparingDouble(MoveTarget::cost)
                .thenComparingLong(choice -> Math.abs(ChronoUnit.DAYS.between(source, choice.date())))
                .thenComparing(MoveTarget::date));
        return choices;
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
        choices.sort(Comparator.<MoveTarget, Boolean>comparing(choice -> !sourceWeek.equals(choice.date().with(DayOfWeek.MONDAY)))
                .thenComparingDouble(MoveTarget::cost)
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
                .filter(GroupWindowService::automaticallyMovable)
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

    private static boolean automaticallyMovable(Schedule row) {
        return row.getSpecialEventId() == null && row.getSickLeaveId() == null
                && (row.getAcademicWeek() == null || HoursRecalculationService.ADDED_REASON.equals(row.getRescheduledReason())
                || BALANCE_REASON.equals(row.getRescheduledReason()) || QUEUE_REASON.equals(row.getRescheduledReason())
                || "Перенос занятия для закрытия окна у группы".equals(row.getRescheduledReason())
                || row.getRescheduledReason() != null && row.getRescheduledReason().startsWith("Сдвиг занятия, чтобы закрыть окно у группы."));
    }

    private boolean tryBalanceMove(CalendarSlotFinder.Calendar calendar, List<MovablePair> movable, MoveTarget target,
                                   int semester, boolean closeWindow, boolean dryRun, Set<Long> affectedLoads) {
        if (movable.size() < target.count()) return false;
        if (target.count() == 1) {
            return movable.stream().anyMatch(pair -> shiftForBalance(calendar, List.of(pair), target.date(), semester,
                    closeWindow, dryRun, affectedLoads));
        }
        if (movable.size() == target.count()) {
            return shiftForBalance(calendar, movable, target.date(), semester, closeWindow, dryRun, affectedLoads);
        }
        for (int first = 0; first < movable.size() - 1; first++) {
            for (int next = first + 1; next < movable.size(); next++) {
                if (shiftForBalance(calendar, List.of(movable.get(first), movable.get(next)), target.date(), semester,
                        closeWindow, dryRun, affectedLoads)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean shiftForBalance(CalendarSlotFinder.Calendar calendar, List<MovablePair> moving, LocalDate target,
                                    int semester, boolean closeWindow, boolean dryRun, Set<Long> affectedLoads) {
        MovablePair first = moving.getFirst();
        LocalDate source = first.original().date();
        Long groupId = first.load().getGroup().getId();
        int oldSlots = CalendarSlotFinder.Calendar.pairMask(calendar.pairsOfGroup(groupId, source));
        int lunch = calendar.lunchSlots(first.load().getGroup());
        int newSlots = oldSlots;
        for (MovablePair pair : moving) newSlots &= ~(1 << pair.original().pairIdx());
        int oldWindows = GenerationGrid.windows(oldSlots, lunch);
        int newWindows = GenerationGrid.windows(newSlots, lunch);
        if ((newWindows & ~oldWindows) != 0 || closeWindow && newWindows == oldWindows) return false;

        int targetSlots = CalendarSlotFinder.Calendar.pairMask(calendar.pairsOfGroup(groupId, target));
        int targetWindows = GenerationGrid.windows(targetSlots, lunch);
        moving.forEach(pair -> calendar.release(pair.schedule().getId(), source));
        List<CalendarSlotFinder.Slot> destinations = new ArrayList<>();
        List<Long> temporaryIds = new ArrayList<>();
        boolean placed = placeTogether(calendar, moving, target, semester, targetSlots, targetWindows, lunch,
                destinations, temporaryIds);
        if (dryRun && placed) return true;
        temporaryIds.forEach(id -> calendar.release(id, target));
        moving.forEach(pair -> calendar.occupy(pair.original(), pair.load(), pair.load().getTeacher().getId(), pair.schedule().getId()));
        if (!placed) return false;
        for (int i = 0; i < moving.size(); i++) {
            var pair = moving.get(i);
            shift(calendar, pair.schedule(), pair.instance(), source, destinations.get(i), pair.hours(),
                    null, closeWindow ? "Перенос занятия для закрытия окна у группы" : BALANCE_REASON, affectedLoads);
        }
        return true;
    }

    private int repackDay(CalendarSlotFinder.Calendar calendar, List<MovablePair> movable, LocalDate day,
                          int semester, int occupied, int lunch, boolean dryRun, Set<Long> affectedLoads) {
        int fixedSlots = occupied;
        for (MovablePair pair : movable) {
            fixedSlots &= ~(1 << pair.original().pairIdx());
            calendar.release(pair.schedule().getId(), day);
        }
        var destinations = new ArrayList<CalendarSlotFinder.Slot>();
        var reservations = new ArrayList<Long>();
        boolean placed = placeTogether(calendar, movable, day, semester, fixedSlots, 0, lunch, destinations, reservations);
        if (!placed || !dryRun) reservations.forEach(id -> calendar.release(id, day));

        int shifted = 0;
        for (int i = 0; i < movable.size(); i++) {
            var pair = movable.get(i);
            boolean changed = placed && destinations.get(i).pairIdx() != pair.original().pairIdx();
            if (changed) {
                shifted++;
                if (!dryRun) {
                    shift(calendar, pair.schedule(), pair.instance(), day, destinations.get(i), pair.hours(),
                            null, "Сдвиг занятия, чтобы закрыть окно у группы.", affectedLoads);
                }
            } else if (!placed || !dryRun) {
                calendar.occupy(pair.original(), pair.load(), pair.load().getTeacher().getId(), pair.schedule().getId());
            }
        }
        return shifted;
    }

    private boolean placeTogether(CalendarSlotFinder.Calendar calendar, List<MovablePair> moving, LocalDate target,
                                  int semester, int occupied, int priorWindows, int lunch,
                                  List<CalendarSlotFinder.Slot> slots, List<Long> temporaryIds) {
        if (slots.size() == moving.size()) return (GenerationGrid.windows(occupied, lunch) & ~priorWindows) == 0;
        var pair = moving.get(slots.size());
        var teacherId = pair.load().getTeacher().getId();
        var request = new CalendarSlotFinder.Request(pair.load(), teacherId, target, target, semester,
                pair.original().room(), pair.original().pairIdx(), 2);
        for (int offset = 0; offset < GenerationGrid.pairsPerDay(); offset++) {
            int pairIndex = (pair.original().pairIdx() + offset) % GenerationGrid.pairsPerDay();
            if ((occupied & (1 << pairIndex)) != 0) continue;
            var outcome = calendar.findInPair(request, pairIndex, true);
            if (!outcome.found()) continue;
            slots.add(outcome.slot());
            temporaryIds.add(calendar.occupyTemporarily(outcome.slot(), pair.load(), teacherId));
            if (placeTogether(calendar, moving, target, semester, occupied | (1 << pairIndex), priorWindows,
                    lunch, slots, temporaryIds)) return true;
            calendar.release(temporaryIds.removeLast(), target);
            slots.removeLast();
        }
        return false;
    }

    CalendarSlotFinder.Slot openSlotFor(CalendarSlotFinder.Calendar calendar, CalendarSlotFinder.Request request,
                                        boolean dryRun, Set<Long> affectedLoads) {
        var load = request.load();
        Long groupId = load.getGroup().getId();
        var dates = calendar.groupDates(request.from(), request.to()).getOrDefault(groupId, Set.of());
        if (dates.isEmpty()) return null;
        var now = LocalDateTime.now(clock);
        var scheduleRows = schedules.findByAcademicYear(calendar.academicYear()).stream().collect(toMap(Schedule::getId, row -> row));
        var dailyInstances = instances.findByLessonDateBetween(request.from(), request.to()).stream()
                .collect(groupingBy(LessonInstance::getLessonDate, toMap(instance -> instance.getSchedule().getId(), instance -> instance)));
        int attempts = 0;
        for (LocalDate day : dates) {
            if (calendar.isGroupBlocked(groupId, day) || calendar.isTeacherAbsent(request.teacherId(), day)
                    || !calendar.fitsAvailability(load.getTeacher(), day, -1)) continue;
            for (var pair : movablePairs(calendar, groupId, day, scheduleRows, dailyInstances.getOrDefault(day, Map.of()), now)) {
                if (load.getId().equals(pair.load().getId())) continue;
                int pairIndex = pair.original().pairIdx();
                if (!calendar.fitsAvailability(load.getTeacher(), day, pairIndex)
                        || calendar.isTeacherBusy(request.teacherId(), day, pairIndex)
                        && !request.teacherId().equals(pair.load().getTeacher().getId())) continue;
                if (++attempts > MAX_SLOT_REPAIR_ATTEMPTS) return null;
                var opened = exchangeForWaiting(calendar, request, pair, dryRun, affectedLoads);
                if (opened != null) return opened;
            }
        }
        return null;
    }

    private CalendarSlotFinder.Slot exchangeForWaiting(CalendarSlotFinder.Calendar calendar, CalendarSlotFinder.Request request,
                                                       MovablePair displaced, boolean dryRun, Set<Long> affectedLoads) {
        var original = displaced.original();
        var day = original.date();
        var oldLoad = displaced.load();
        var oldTeacherId = oldLoad.getTeacher().getId();
        calendar.release(displaced.schedule().getId(), day);
        var requestAtDay = new CalendarSlotFinder.Request(request.load(), request.teacherId(), day, day, request.semester(),
                request.preferredRoom(), original.pairIdx(), request.maxLoadPerDay());
        var opened = calendar.findInPair(requestAtDay, original.pairIdx(), false).slot();
        CalendarSlotFinder.Slot destination = null;
        if (opened != null) {
            long reserved = calendar.occupyTemporarily(opened, request.load(), request.teacherId());
            var move = new CalendarSlotFinder.Request(oldLoad, oldTeacherId, request.from(), request.to(), request.semester(),
                    original.room(), original.pairIdx(), 2);
            destination = calendar.findPacedWithoutWindows(move).slot();
            calendar.release(reserved, day);
        }
        if (destination == null) {
            calendar.occupy(original, oldLoad, oldTeacherId, displaced.schedule().getId());
            return null;
        }
        if (dryRun) {
            calendar.occupyTemporarily(destination, oldLoad, oldTeacherId);
        } else {
            shift(calendar, displaced.schedule(), displaced.instance(), day, destination, displaced.hours(),
                    null, QUEUE_REASON, affectedLoads);
        }
        return opened;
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

                    if (!overLimit && closeGap(calendar, future, day, occupied, lunch, now, year, sickLeaveId, reason, affectedLoads)) {
                        shifted++;
                        continue;
                    }
                    String cause = overLimit ? "У группы больше четырёх пар в день." : "Нужно освободить группу от окна.";
                    if (overLimit && returnToQueue(calendar, future, day, occupied, lunch, year, sickLeaveId, cause, affectedLoads)) {
                        queued++;
                        continue;
                    }
                    warnings.add(overLimit ? group.getName() + " · " + day + ". " + cause
                            : "Окно у группы " + group.getName() + " · " + day + ", " + (gap + 1) + "-я пара.");
                    break;
                }
            }
        }
        affectedLoads.forEach(monthlyRecords::recalculateHoursForLoad);
        return new Outcome(shifted, queued, List.copyOf(warnings));
    }

    private boolean closeGap(CalendarSlotFinder.Calendar calendar, List<Schedule> future, LocalDate day,
                             int occupied, int lunch, LocalDateTime now, int year, Long sickLeaveId,
                             String reason, Set<Long> affectedLoads) {
        int windows = Integer.bitCount(GenerationGrid.windows(occupied, lunch));
        int week = AcademicYearUtil.academicWeek(day, year);
        for (Schedule source : future) {
            if (sickLeaveId == null && !automaticallyMovable(source)) continue;
            int sourceSlots = GenerationGrid.slotsBetween(source.getStartTime(), source.getEndTime());
            if (Integer.bitCount(sourceSlots) != 1) continue;
            var load = source.getTeacherLoad();
            var teacher = load.getTeacher();
            if (teacher == null || calendar.isTeacherAbsent(teacher.getId(), day)) continue;
            var instance = instances.findByScheduleIdAndLessonDate(source.getId(), day).orElse(null);
            if (instance != null && (instance.getStatus() != LessonInstance.Status.PLANNED || instance.getClassroomOverride() != null)) continue;
            int hours = instance == null ? HourAccountingService.pairHours(source) : instance.getDurationHours();
            if (hours < 1 || hours > 2) continue;
            int students = load.getGroup().getStudentCount() == null ? 0 : load.getGroup().getStudentCount();
            int bestWindows = windows;
            CalendarSlotFinder.Slot best = null;
            for (int pair = 0; pair < GenerationGrid.pairsPerDay(); pair++) {
                int slot = 1 << pair;
                if (((occupied | lunch) & slot) != 0 || !day.atTime(GenerationGrid.start(pair)).isAfter(now)) continue;
                int remaining = Integer.bitCount(GenerationGrid.windows((occupied & ~sourceSlots) | slot, lunch));
                if (remaining >= bestWindows || calendar.isTeacherBusy(teacher.getId(), day, pair)
                        || !calendar.fitsAvailability(teacher, day, pair)) continue;
                String room = calendar.freeRoom(source.getClassroom(), day, pair, students, load.getDiscipline().getName());
                if (room != null) {
                    bestWindows = remaining;
                    best = new CalendarSlotFinder.Slot(day, pair, room, week, false);
                }
            }
            if (best != null) {
                String note = "Сдвиг занятия, чтобы закрыть окно у группы. " + reason;
                shift(calendar, source, instance, day, best, hours, sickLeaveId, note, affectedLoads);
                return true;
            }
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

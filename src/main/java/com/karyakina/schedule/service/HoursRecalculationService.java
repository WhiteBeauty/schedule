package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.LessonInstance;
import com.karyakina.schedule.domain.MonthlyRecord;
import com.karyakina.schedule.domain.Notification;
import com.karyakina.schedule.domain.Schedule;
import com.karyakina.schedule.domain.SickLeave;
import com.karyakina.schedule.domain.SpecialEvent;
import com.karyakina.schedule.domain.TeacherLoad;
import com.karyakina.schedule.domain.UnresolvedReschedule;
import com.karyakina.schedule.repository.LessonInstanceRepository;
import com.karyakina.schedule.repository.MonthlyRecordRepository;
import com.karyakina.schedule.repository.ScheduleRepository;
import com.karyakina.schedule.repository.SickLeaveRepository;
import com.karyakina.schedule.repository.SpecialEventRepository;
import com.karyakina.schedule.repository.TeacherLoadRepository;
import com.karyakina.schedule.repository.UnresolvedRescheduleRepository;
import com.karyakina.schedule.service.generator.GenerationGrid;
import com.karyakina.schedule.service.generator.TeacherAvailability;
import com.karyakina.schedule.util.AcademicYearUtil;
import com.karyakina.schedule.util.ScheduleOccurrence;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.stream.Collectors;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

@Service
@RequiredArgsConstructor
@Slf4j
public class HoursRecalculationService {

    static final String ADDED_REASON = "Доп. пара: пересчёт часов";
    private static final String SHORTENED_REASON = "Занятие сокращено до ";
    static final String UNRESOLVED_PREFIX = "Пересчёт часов: ";
    private static final int MAX_SAME_LOAD_PER_DAY = 2;

    private final TeacherLoadRepository loadRepository;
    private final ScheduleRepository scheduleRepository;
    private final LessonInstanceRepository instanceRepository;
    private final SickLeaveRepository sickLeaveRepository;
    private final SpecialEventRepository specialEventRepository;
    private final UnresolvedRescheduleRepository unresolvedRepository;
    private final LessonInstanceService lessonInstanceService;
    private final CalendarSlotFinder slotFinder;
    private final MonthlyRecordRepository monthlyRecordRepository;
    private final HourAccountingService hourAccountingService;
    private final GroupWindowService groupWindowService;
    private final MonthlyRecordService monthlyRecordService;
    private final java.time.Clock clock;
    private final SettingsService settings;
    private final NotificationService notifications;

    public record Change(Long loadId, String groupName, String disciplineName, String teacherName,
                         LocalDate date, int pairNumber, String classroom, String note) {
    }

    public record LoadBalance(Long loadId, String groupName, String disciplineName, String teacherName,
                              int targetHours, int deliveredHours, int futureHours, int balanceHours) {
    }

    public record Result(int academicYear, int semester, boolean dryRun, int loadsChecked,
                         List<LoadBalance> imbalances, List<Change> added, List<Change> cancelled, int moved,
                         int remainingHours, List<String> unresolved, Set<Long> uncoveredLoadIds) {
        long shortenedOccurrences() {
            return cancelled.stream().filter(change -> change.note().startsWith(SHORTENED_REASON)).count();
        }
    }

    private record Plan(TeacherLoad load, Long teacherId, int balance, boolean completed, List<Occurrence> future) {
    }

    private record Occurrence(Schedule schedule, LocalDate date, int hours, LessonInstance instance) {
    }

    private record PlacementResult(int remainingHours, int moved) {
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void afterHoursCredited(int year, int semester, Collection<Long> creditedIds) {
        afterAccounting(year, semester, creditedIds, List.of());
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void afterAccounting(int year, int semester, Collection<Long> creditedIds, Collection<Long> cappedIds) {
        cappedIds.forEach(monthlyRecordService::recalculateHoursForLoad);
        if ((creditedIds.isEmpty() && cappedIds.isEmpty()) || !canRecalculate(year, semester)) return;
        boolean queued = unresolvedRepository.findByAcademicYearOrderByOriginalDateAsc(year).stream()
                .anyMatch(item -> item.belongsTo(semester));
        if (queued || !cappedIds.isEmpty()) {
            Set<Long> affected = new HashSet<>(creditedIds);
            affected.addAll(cappedIds);
            recalculate(year, semester, affected, false);
            return;
        }
        var closingLoads = loadsNeedingFinalRecalculation(loadRepository.findAllById(creditedIds), year, semester);
        if (!closingLoads.isEmpty()) recalculate(year, semester, closingLoads, false);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void recheckCompleted(int year, int semester) {
        if (!canRecalculate(year, semester)) return;
        var closingLoads = loadsNeedingFinalRecalculation(loadRepository.findByAcademicYear(year), year, semester);
        if (!closingLoads.isEmpty()) recalculate(year, semester, closingLoads, false);
    }

    private boolean canRecalculate(int year, int semester) {
        if (semester < 1 || semester > 2 || !settings.isPaceRecalculationEnabled()) return false;
        return !LocalDate.now(clock).isAfter(AcademicYearUtil.semesterEnd(semester, year));
    }

    private List<Long> loadsNeedingFinalRecalculation(List<TeacherLoad> loads, int year, int semester) {
        return loads.stream()
                .filter(load -> Integer.valueOf(year).equals(load.getAcademicYear()) && load.getTeacher() != null
                        && !Boolean.TRUE.equals(load.getOverload()) && HourAccountingService.plannedInSemester(load, semester) > 0)
                .filter(load -> hourAccountingService.remainingForCredit(load, semester) <= 1)
                .map(TeacherLoad::getId).toList();
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public Result recalculate(int academicYear, int semester, Collection<Long> onlyLoadIds, boolean dryRun) {
        boolean allLoads = onlyLoadIds == null || onlyLoadIds.isEmpty();
        List<String> dayWarnings = new ArrayList<>();
        int moved = 0;
        if (!dryRun && allLoads) {
            moved = groupWindowService.normalizeSemester(academicYear, semester).shiftedInDay();
        }
        Result first = recalculateOnce(academicYear, semester, onlyLoadIds, dryRun);
        if (dryRun) {
            if (!allLoads || !first.added().isEmpty() || !first.cancelled().isEmpty()) return first;
            var balance = groupWindowService.balanceSemester(academicYear, semester, Set.of(), true);
            return new Result(academicYear, semester, true, first.loadsChecked(), first.imbalances(),
                    first.added(), first.cancelled(), balance.moved(), first.remainingHours(),
                    combinedWarnings(first.unresolved(), balance.warnings()), first.uncoveredLoadIds());
        }

        List<Change> added = new ArrayList<>(first.added());
        List<Change> cancelled = new ArrayList<>(first.cancelled());
        Result last = first;
        moved += first.moved();
        for (int round = 0; round < 4 && (!last.added().isEmpty() || !last.cancelled().isEmpty() || last.moved() > 0); round++) {
            last = recalculateOnce(academicYear, semester, onlyLoadIds, false);
            added.addAll(last.added());
            cancelled.addAll(last.cancelled());
            moved += last.moved();
        }

        Set<Long> touched = new HashSet<>();
        added.forEach(change -> touched.add(change.loadId()));
        cancelled.forEach(change -> touched.add(change.loadId()));
        var activeGroups = allLoads ? Set.<Long>of() : groupsOf(touched);
        var balance = allLoads || !activeGroups.isEmpty()
                ? groupWindowService.balanceSemester(academicYear, semester, activeGroups, false)
                : new GroupWindowService.BalanceOutcome(0, List.of());
        moved += balance.moved();
        if (balance.moved() > 0 && last.remainingHours() > 0) {
            last = recalculateOnce(academicYear, semester, onlyLoadIds, false);
            last.added().forEach(change -> touched.add(change.loadId()));
            last.cancelled().forEach(change -> touched.add(change.loadId()));
            added.addAll(last.added());
            cancelled.addAll(last.cancelled());
            moved += last.moved();
            if (!last.added().isEmpty() || !last.cancelled().isEmpty()) {
                if (!allLoads) activeGroups = groupsOf(touched);
                balance = groupWindowService.balanceSemester(academicYear, semester, activeGroups, false);
                moved += balance.moved();
            }
        }
        dayWarnings.addAll(balance.warnings());
        if (allLoads || !activeGroups.isEmpty()) {
            var compact = groupWindowService.normalizeSemester(academicYear, semester, activeGroups);
            moved += compact.shiftedInDay();
            dayWarnings.addAll(compact.warnings());
        }
        touched.forEach(monthlyRecordService::recalculateHoursForLoad);
        log.info("Пересчёт по часам (год {}, семестр {}, нагрузок {}): добавлено записей {}, убрано {}, перенесено {}, не размещено {} ч по {} нагрузкам",
                academicYear, semester, allLoads ? "все" : onlyLoadIds.size(), added.size(), cancelled.size(),
                moved, last.remainingHours(), last.uncoveredLoadIds().size());
        last.unresolved().forEach(warning -> log.info("Пересчёт по часам: {}", warning));
        return new Result(academicYear, semester, false, first.loadsChecked(), first.imbalances(), added, cancelled,
                moved, last.remainingHours(), combinedWarnings(dayWarnings, last.unresolved()), last.uncoveredLoadIds());
    }

    private Set<Long> groupsOf(Set<Long> loadIds) {
        return loadRepository.findAllById(loadIds).stream().filter(load -> load.getGroup() != null)
                .map(load -> load.getGroup().getId()).collect(Collectors.toSet());
    }

    private static List<String> combinedWarnings(List<String> first, List<String> second) {
        return java.util.stream.Stream.concat(first.stream(), second.stream()).distinct().toList();
    }

    private Result recalculateOnce(int academicYear, int semester, Collection<Long> onlyLoadIds, boolean dryRun) {
        LocalDate semStart = AcademicYearUtil.semesterStart(semester, academicYear);
        LocalDate semEnd = AcademicYearUtil.semesterEnd(semester, academicYear);
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();

        List<LoadBalance> imbalances = new ArrayList<>();
        List<Change> added = new ArrayList<>();
        List<Change> cancelled = new ArrayList<>();
        List<String> unresolved = new ArrayList<>();
        if (today.isAfter(semEnd)) {
            unresolved.add("Семестр " + semester + " уже закончился, пересчитывать нечего.");
            return new Result(academicYear, semester, dryRun, 0, imbalances, added, cancelled, 0, 0, unresolved, new HashSet<>());
        }

        Map<Long, List<Schedule>> byLoad = new HashMap<>();
        for (Schedule s : scheduleRepository.findByAcademicYear(academicYear)) {
            if (s.getTeacherLoad() == null) continue;
            if (s.getSemester() != null && s.getSemester() != semester) continue;
            byLoad.computeIfAbsent(s.getTeacherLoad().getId(), k -> new ArrayList<>()).add(s);
        }
        Map<String, LessonInstance> instances = new HashMap<>();
        Map<Long, Integer> foreignCredited = new HashMap<>();
        for (LessonInstance li : instanceRepository.findByLessonDateBetween(semStart, semEnd)) {
            if (li.getSchedule() == null) continue;
            instances.put(li.getSchedule().getId() + "_" + li.getLessonDate(), li);
            TeacherLoad slotLoad = li.getSchedule().getTeacherLoad();
            if (li.getTeacherLoad() != null && slotLoad != null && !li.getTeacherLoad().getId().equals(slotLoad.getId())
                    && LessonInstanceService.isCredited(li)) {
                foreignCredited.merge(li.getTeacherLoad().getId(), nz(li.getDurationHours()), Integer::sum);
            }
        }
        List<SickLeave> sickLeaves = sickLeaveRepository.findAll();
        Map<Long, List<SpecialEvent>> eventsByGroup = new HashMap<>();
        Map<Long, String> eventReasons = new HashMap<>();
        for (SpecialEvent e : specialEventRepository.findByAcademicYear(academicYear)) {
            String reason = e.getNote() == null || e.getNote().isBlank() ? MonthScheduleService.typeLabel(e.getType()) : e.getNote();
            eventReasons.put(e.getId(), reason);
            if (e.getGroup() != null) eventsByGroup.computeIfAbsent(e.getGroup().getId(), k -> new ArrayList<>()).add(e);
        }
        CalendarSlotFinder.Calendar calendar = slotFinder.open(academicYear, today.isAfter(semStart) ? today : semStart, semEnd);

        int checked = 0;
        List<Plan> plans = new ArrayList<>();
        Set<Long> uncovered = new HashSet<>();
        Set<Long> balanced = new HashSet<>();
        var yearLoads = loadRepository.findByAcademicYear(academicYear);
        Map<Long, TeacherLoad> yearLoadsById = yearLoads.stream().collect(Collectors.toMap(TeacherLoad::getId, l -> l));
        var monthRecords = monthlyRecordRepository.findByTeacherLoadIdIn(yearLoadsById.keySet()).stream()
                .collect(Collectors.groupingBy(record -> record.getTeacherLoad().getId()));
        var queue = unresolvedRepository.findByAcademicYearOrderByOriginalDateAsc(academicYear).stream()
                .filter(item -> item.getTeacherLoadId() != null && item.belongsTo(semester, yearLoadsById.get(item.getTeacherLoadId()))).toList();
        var waiting = queue.stream().collect(Collectors.groupingBy(UnresolvedReschedule::getTeacherLoadId));
        boolean scoped = onlyLoadIds != null && !onlyLoadIds.isEmpty();
        for (TeacherLoad load : yearLoads) {
            if (!waiting.containsKey(load.getId()) && !(scoped ? onlyLoadIds.contains(load.getId()) : byLoad.containsKey(load.getId()))) continue;
            if (load.getTeacher() == null) continue;
            if (Boolean.TRUE.equals(load.getOverload()) || load.getGroup() == null || load.getDiscipline() == null) continue;
            if (ScheduleGeneratorService.isPracticeOrDriving(load.getDiscipline().getName())) continue;
            int semesterPlan = HourAccountingService.plannedInSemester(load, semester);
            var budget = hourAccountingService.creditBalance(load, semester, today, monthRecords.getOrDefault(load.getId(), List.of()));
            int target = budget.effectivePlan(semesterPlan);
            boolean completed = budget.remaining(semesterPlan) == 0;
            checked++;

            Long teacherId = load.getTeacher() != null ? load.getTeacher().getId() : null;
            List<SpecialEvent> groupEvents = eventsByGroup.getOrDefault(load.getGroup().getId(), List.of());
            int pendingPast = 0;
            int covered = 0;
            int future = 0;
            int pastScheduled = 0;
            List<Occurrence> futureOccurrences = new ArrayList<>();
            for (LocalDate d = semStart; !d.isAfter(semEnd); d = d.plusDays(1)) {
                if (!AcademicYearUtil.isWorkDay(d) || AcademicYearUtil.isVacation(d)) continue;
                int week = AcademicYearUtil.academicWeek(d, academicYear);
                for (Schedule s : byLoad.getOrDefault(load.getId(), List.of())) {
                    if (!ScheduleOccurrence.occursOn(s, d, week, semester)) continue;
                    LessonInstance li = instances.get(s.getId() + "_" + d);
                    LessonInstance.Status status = li == null ? LessonInstance.Status.PLANNED : li.getStatus();
                    int hours = li != null && li.getDurationHours() != null ? li.getDurationHours() : HourAccountingService.pairHours(s);
                    boolean past = d.isBefore(today) || (d.equals(today) && !s.getEndTime().isAfter(now.toLocalTime()));
                    if (status == LessonInstance.Status.REPLACED && completed && !LessonInstanceService.isCredited(li)
                            && d.atTime(s.getStartTime()).isAfter(now)) {
                        future += hours;
                        futureOccurrences.add(new Occurrence(s, d, hours, li));
                        continue;
                    }
                    if (status == LessonInstance.Status.REPLACED || status == LessonInstance.Status.INDEPENDENT_WORK) {
                        boolean ownCredit = li.getTeacherLoad() != null && li.getTeacherLoad().getId().equals(load.getId())
                                && LessonInstanceService.isCredited(li);
                        if (!ownCredit) covered += hours;
                        if (past) pastScheduled += hours;
                        continue;
                    }
                    if (status == LessonInstance.Status.CONFIRMED) {
                        if (past) pastScheduled += hours;
                        continue;
                    }
                    if (status != LessonInstance.Status.PLANNED) continue;
                    if (blockedByEvent(groupEvents, load, d)
                            || ((past || !completed) && isAbsent(sickLeaves, teacherId, d))) continue;
                    if (past) {
                        pendingPast += hours;
                        pastScheduled += hours;
                    } else {
                        future += hours;
                        if (d.atTime(s.getStartTime()).isAfter(now)) futureOccurrences.add(new Occurrence(s, d, hours, li));
                    }
                }
            }

            int read = Math.max(0, budget.creditedInSemester() - foreignCredited.getOrDefault(load.getId(), 0));
            int delivered = read + covered + pendingPast;
            int possible = pastScheduled + 2;
            if (read < target && read > 0 && delivered > possible && read > pastScheduled) {
                unresolved.add(load.getDiscipline().getName() + ", " + load.getGroup().getName() + ": вычитано "
                        + read + " ч, а по расписанию к сегодняшнему дню могло пройти не больше " + pastScheduled
                        + " ч, сверьте вычитанное с журналом.");
            }
            int balance = target - delivered - future;
            if (balance == 0) {
                balanced.add(load.getId());
                continue;
            }
            imbalances.add(new LoadBalance(load.getId(), load.getGroup().getName(), load.getDiscipline().getName(),
                    teacherName(load), target, delivered, future, balance));
            plans.add(new Plan(load, teacherId, balance, completed, futureOccurrences));
        }

        // сначала снимаем лишнее у тех кто отчитал потом ставим недостающее
        Map<Long, Set<LocalDate>> holes = new HashMap<>();
        for (Plan plan : plans) {
            if (plan.balance() < 0) {
                int surplus = -plan.balance();
                int removed = removePairs(plan, surplus, calendar, dryRun, cancelled, added, holes);
                if (removed == surplus) balanced.add(plan.load().getId());
            }
        }
        plans.sort(Comparator.<Plan, Boolean>comparing(plan -> waiting.containsKey(plan.load().getId()))
                .thenComparingDouble(plan -> plan.balance() / placementFlexibility(plan.load())).reversed()
                .thenComparing(plan -> plan.load().getId()));
        int remainingHours = 0;
        int moved = 0;
        Set<Long> displacedLoads = new HashSet<>();
        for (Plan plan : plans) {
            if (plan.balance() <= 0) continue;
            var placement = addPairs(plan.load(), plan.teacherId(), plan.balance(), today.isBefore(semStart) ? semStart : today, semEnd,
                    semester, academicYear, calendar, dryRun, waiting.getOrDefault(plan.load().getId(), List.of()),
                    eventReasons, added, unresolved, displacedLoads);
            remainingHours += placement.remainingHours();
            moved += placement.moved();
            if (placement.remainingHours() == 0) balanced.add(plan.load().getId());
            else uncovered.add(plan.load().getId());
        }
        if (!dryRun) displacedLoads.forEach(monthlyRecordService::recalculateHoursForLoad);
        if (!dryRun && !holes.isEmpty()) {
            var windows = groupWindowService.closeWindows(holes, academicYear, null, "После пересчёта часов снята лишняя пара.");
            moved += windows.shiftedInDay();
        }

        if (!dryRun && !balanced.isEmpty()) {
            dropUnresolved(queue, u -> balanced.contains(u.getTeacherLoadId()));
        }
        return new Result(academicYear, semester, dryRun, checked, imbalances, added, cancelled, moved, remainingHours, unresolved, uncovered);
    }

    private static double placementFlexibility(TeacherLoad load) {
        var availability = TeacherAvailability.of(load.getTeacher());
        int days = GenerationGrid.days() - availability.daysOff().size();
        if (availability.maxDays() > 0) days = Math.min(days, availability.maxDays());
        return Math.max(1, days * (GenerationGrid.pairsPerDay() - availability.forbiddenPairs().size()));
    }

    private static boolean blockedByEvent(List<SpecialEvent> events, TeacherLoad load, LocalDate date) {
        for (SpecialEvent e : events) {
            if (date.isBefore(e.getStartDate()) || date.isAfter(e.getEndDate())) continue;
            if (e.getTeacherLoad() != null && e.getTeacherLoad().getId().equals(load.getId())) continue;
            return true;
        }
        return false;
    }

    public record ReadHoursFix(Long loadId, String groupName, String disciplineName, String teacherName,
                               int currentReadHours, int journalHours) {
    }

    public record RebuildResult(boolean applied, int loadsChanged, int currentTotal, int journalTotal,
                                List<ReadHoursFix> changes) {
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public RebuildResult rebuildReadHoursFromJournal(int academicYear, boolean apply) {
        Map<Long, Integer> total = new HashMap<>();
        Map<Long, Map<Integer, Integer>> perMonth = new HashMap<>();
        LocalDateTime now = LocalDateTime.now(clock);
        for (LessonInstance li : instanceRepository.findByAcademicYear(academicYear)) {
            if (li.getTeacherLoad() == null || !LessonInstanceService.isCredited(li) || !LessonInstanceService.hasEnded(li, now)) continue;
            int hours = nz(li.getDurationHours());
            total.merge(li.getTeacherLoad().getId(), hours, Integer::sum);
            perMonth.computeIfAbsent(li.getTeacherLoad().getId(), k -> new HashMap<>())
                    .merge(li.getLessonDate().getMonthValue(), hours, Integer::sum);
        }
        List<ReadHoursFix> changes = new ArrayList<>();
        int currentTotal = 0;
        int journalTotal = 0;
        for (TeacherLoad load : loadRepository.findByAcademicYear(academicYear)) {
            int current = nz(load.getReadHours());
            int journal = total.getOrDefault(load.getId(), 0);
            currentTotal += current;
            journalTotal += journal;
            if (current == journal) continue;
            changes.add(new ReadHoursFix(load.getId(),
                    load.getGroup() != null ? load.getGroup().getName() : "—",
                    load.getDiscipline() != null ? load.getDiscipline().getName() : "—",
                    teacherName(load), current, journal));
            if (apply) {
                load.setReadHours(journal);
                loadRepository.save(load);
                Map<Integer, Integer> months = perMonth.getOrDefault(load.getId(), Map.of());
                for (MonthlyRecord record : monthlyRecordRepository.findByTeacherLoadId(load.getId())) {
                    if (record.getYear() != null && !record.getYear().equals(load.getAcademicYear())) continue;
                    record.setConductedHours(months.getOrDefault(record.getMonth(), 0));
                    record.setAdjustedHours(null);
                    record.setChangedBy("system:rebuild-from-journal");
                    monthlyRecordRepository.save(record);
                }
            }
        }
        return new RebuildResult(apply, changes.size(), currentTotal, journalTotal, changes);
    }

    private PlacementResult addPairs(TeacherLoad load, Long teacherId, int hours, LocalDate from, LocalDate semEnd,
                                     int semester, int academicYear, CalendarSlotFinder.Calendar calendar, boolean dryRun,
                                     List<UnresolvedReschedule> pending, Map<Long, String> eventReasons,
                                     List<Change> added, List<String> unresolved, Set<Long> displacedLoads) {
        var transfers = pending.stream().filter(u -> u.getOriginalDate() != null && eventReasons.containsKey(u.getSpecialEventId())).toList();
        Set<Long> placedTransfers = new HashSet<>();
        int placedHours = 0;
        int nextTransfer = 0;
        int moved = 0;
        String lastFailure = null;
        String preferredRoom = scheduleRepository.findByTeacherLoadId(load.getId()).stream()
                .map(Schedule::getClassroom).filter(r -> r != null && !r.isBlank()).findFirst().orElse(null);
        boolean spreadAcrossWeeks = hours > 2 || pending.isEmpty();
        while (placedHours < hours) {
            UnresolvedReschedule transfer = nextTransfer < transfers.size() ? transfers.get(nextTransfer) : null;
            var request = new CalendarSlotFinder.Request(load, teacherId, from, semEnd, semester,
                    preferredRoom, -1, MAX_SAME_LOAD_PER_DAY);
            CalendarSlotFinder.Outcome outcome = transfer == null
                    ? calendar.findForPace(request, hours - placedHours > 2, spreadAcrossWeeks)
                    : calendar.find(request);
            CalendarSlotFinder.Slot slot = outcome.slot();
            if (slot == null || slot.createsWindow()) {
                var repaired = groupWindowService.openSlotFor(calendar, request, dryRun, displacedLoads);
                if (repaired != null) {
                    slot = repaired;
                    moved++;
                }
            }
            if (slot == null) {
                lastFailure = outcome.diagnostics().describe(CalendarSlotFinder.weekCap(load.getGroup()));
                break;
            }
            if (dryRun && slot.createsWindow()) {
                unresolved.add("Окно у группы " + load.getGroup().getName() + " · " + slot.date()
                        + ", занятие «" + load.getDiscipline().getName() + "».");
            }
            if (transfer != null) nextTransfer++;
            int requestedHours = transfer == null || nz(transfer.getHours()) <= 0 ? 2 : transfer.getHours();
            int lessonHours = Math.min(hours - placedHours, Math.min(2, requestedHours));
            String reason = transfer == null ? ADDED_REASON : eventReasons.get(transfer.getSpecialEventId());
            Long scheduleId = null;
            if (!dryRun) {
                Schedule row = scheduleRepository.save(Schedule.builder()
                        .teacherLoad(load)
                        .dayOfWeek(slot.date().getDayOfWeek())
                        .startTime(GenerationGrid.start(slot.pairIdx()))
                        .endTime(GenerationGrid.endForHours(slot.pairIdx(), lessonHours))
                        .classroom(slot.room())
                        .academicWeek(slot.week())
                        .academicYear(academicYear)
                        .semester(semester)
                        .specialEventId(transfer == null ? null : transfer.getSpecialEventId())
                        .rescheduledFromDate(transfer == null ? null : transfer.getOriginalDate())
                        .rescheduledReason(reason)
                        .build());
                scheduleId = row.getId();
                String details = load.getDiscipline().getName() + " · " + load.getGroup().getName() + ". ";
                if (transfer != null) {
                    placedTransfers.add(transfer.getId());
                    details += "Было " + transfer.getOriginalDate()
                            + (transfer.getOriginalStartTime() == null ? "" : " " + transfer.getOriginalStartTime()) + ". Стало ";
                }
                notifications.notifyTeacher(load.getTeacher(), Notification.Type.SCHEDULE_CHANGED,
                        transfer == null ? "Добавлено занятие" : "Перенос занятия",
                        details + slot.date() + " " + row.getStartTime() + "–" + row.getEndTime()
                                + ", ауд. " + slot.room() + ". Причина — "
                                + (transfer == null ? "для выполнения плана семестра не хватало часов" : reason) + ".", null, "/schedule", false);
            }
            calendar.occupy(slot, load, teacherId, scheduleId);
            placedHours += lessonHours;
            added.add(new Change(load.getId(), load.getGroup().getName(), load.getDiscipline().getName(),
                    teacherName(load), slot.date(), slot.pairIdx() + 1, slot.room(), reason));
        }

        if (!dryRun) {
            dropUnresolved(pending, u -> placedTransfers.contains(u.getId()) || u.getSpecialEventId() == null && u.getReason() != null
                    && (u.getReason().startsWith(UNRESOLVED_PREFIX) || u.getReason().startsWith("Автосоставление")));
        }
        int missing = hours - placedHours;
        if (missing > 0) {
            String detail = " до конца семестра нет свободных слотов"
                    + (lastFailure != null ? " (" + lastFailure + ")" : "") + ".";
            unresolved.add(load.getDiscipline().getName() + ", " + load.getGroup().getName() + ": не хватает " + missing + " ч," + detail);
            int outstandingTransfers = transfers.subList(nextTransfer, transfers.size()).stream()
                    .mapToInt(item -> item.getHours() == null ? 2 : item.getHours()).sum();
            int missingHours = Math.max(0, missing - outstandingTransfers);
            if (!dryRun && missingHours > 0) {
                unresolvedRepository.save(UnresolvedReschedule.builder()
                        .teacherLoadId(load.getId())
                        .groupId(load.getGroup().getId())
                        .groupName(load.getGroup().getName())
                        .disciplineName(load.getDiscipline().getName())
                        .teacherName(teacherName(load))
                        .hours(missingHours)
                        .reason(UNRESOLVED_PREFIX + "не хватает " + missingHours + " ч," + detail)
                        .academicYear(academicYear)
                        .semester(semester)
                        .build());
            }
        }
        return new PlacementResult(missing, moved);
    }

    // пачкой по id чтобы не падать если запись уже убрали из окна не вставших пар
    private void dropUnresolved(List<UnresolvedReschedule> items, java.util.function.Predicate<UnresolvedReschedule> filter) {
        List<Long> ids = items.stream()
                .filter(filter).map(UnresolvedReschedule::getId).toList();
        if (!ids.isEmpty()) {
            unresolvedRepository.deleteAllByIdInBatch(ids);
        }
    }

    private int removePairs(Plan plan, int surplusHours, CalendarSlotFinder.Calendar calendar,
                             boolean dryRun, List<Change> cancelled, List<Change> added, Map<Long, Set<LocalDate>> holes) {
        TeacherLoad load = plan.load();
        List<Occurrence> candidates = new ArrayList<>(plan.future());
        Long groupId = load.getGroup().getId();
        int semester = candidates.isEmpty() ? 0 : AcademicYearUtil.semesterOfDate(candidates.getFirst().date());
        var pace = calendar.pace(load, semester, !plan.completed());
        int lunch = calendar.lunchSlots(load.getGroup());
        int removed = 0;
        while (removed < surplusHours) {
            int remaining = surplusHours - removed;
            Occurrence best = candidates.stream().filter(occurrence -> occurrence.hours() <= remaining)
                    .min(Comparator.<Occurrence>comparingDouble(occurrence -> {
                                int count = calendar.groupDayCount(groupId, occurrence.date());
                                int slots = CalendarSlotFinder.Calendar.pairMask(calendar.groupPairs(groupId, occurrence.date()));
                                int source = GenerationGrid.slotsBetween(occurrence.schedule().getStartTime(), occurrence.schedule().getEndTime());
                                int extraWindows = Integer.bitCount(GenerationGrid.windows(slots & ~source, lunch)
                                        & ~GenerationGrid.windows(slots, lunch));
                                return pace.changeCost(occurrence.date(), Math.max(1, count), -1, false) + 50 * extraWindows;
                            }).thenComparing(Occurrence::date, Comparator.reverseOrder())
                            .thenComparing(occurrence -> occurrence.schedule().getStartTime(), Comparator.reverseOrder()))
                    .orElse(null);
            if (best == null) break;
            TreeSet<Integer> slots = calendar.pairsOfGroup(groupId, best.date());
            int pairIdx = GenerationGrid.pairIndex(best.schedule().getStartTime());
            if (!slots.isEmpty() && pairIdx != slots.first() && pairIdx != slots.last()) {
                holes.computeIfAbsent(groupId, key -> new TreeSet<>()).add(best.date());
            }
            cancelOccurrence(plan, best, calendar, dryRun, cancelled);
            pace.removed(best.date());
            candidates.remove(best);
            removed += best.hours();
        }
        if (removed < surplusHours && !candidates.isEmpty()) {
            Occurrence occurrence = candidates.stream().max(Comparator.comparing(Occurrence::date)
                    .thenComparing(item -> item.schedule().getStartTime())).orElseThrow();
            int reduction = surplusHours - removed;
            shortenOccurrence(occurrence, occurrence.hours() - reduction, dryRun, cancelled, added);
            removed += reduction;
        }
        return removed;
    }

    private void shortenOccurrence(Occurrence occurrence, int hours, boolean dryRun,
                                   List<Change> cancelled, List<Change> added) {
        Schedule original = occurrence.schedule();
        TeacherLoad load = original.getTeacherLoad();
        LocalDate date = occurrence.date();
        LocalTime end = original.getStartTime().plusMinutes(hours == 1 ? 45 : 60L * hours);
        String note = SHORTENED_REASON + hours + " акад. ч. по остатку семестрового плана";
        if (!dryRun) {
            lessonInstanceService.cancelOccurrence(original, date, occurrence.instance(), note, true);
            scheduleRepository.save(original.toBuilder().id(null)
                    .academicWeek(AcademicYearUtil.academicWeek(date, original.getAcademicYear()))
                    .activeFromWeek(null).activeUntilWeek(null)
                    .endTime(end).rescheduledReason(note).build());
            notifications.notifyTeacher(load.getTeacher(), Notification.Type.SCHEDULE_CHANGED, "Изменена длительность занятия",
                    load.getDiscipline().getName() + " · " + load.getGroup().getName() + " · " + date + " "
                            + original.getStartTime() + "–" + end + ". Причина — " + note + ".", null, "/schedule", false);
        }
        var change = change(occurrence, note);
        cancelled.add(change);
        added.add(change);
    }

    private void cancelOccurrence(Plan plan, Occurrence o, CalendarSlotFinder.Calendar calendar, boolean dryRun,
                                  List<Change> cancelled) {
        TeacherLoad load = plan.load();
        String note = LessonInstanceService.removalReason(plan.completed());
        if (!dryRun) {
            LessonInstance removed = lessonInstanceService.cancelOccurrence(o.schedule(), o.date(), o.instance(), note, true);
            String message = load.getDiscipline().getName() + " · " + load.getGroup().getName() + " · "
                    + o.date() + " " + o.schedule().getStartTime() + ". Причина — " + note + ".";
            notifications.notifyTeacher(load.getTeacher(), Notification.Type.SCHEDULE_CHANGED,
                    "Снята лишняя пара", message, null, "/schedule", false);
            if (!removed.getActualTeacher().getId().equals(load.getTeacher().getId())) {
                notifications.notifyTeacher(removed.getActualTeacher(), Notification.Type.SCHEDULE_CHANGED,
                        "Снята лишняя пара", message, null, "/schedule", false);
            }
        }
        calendar.release(o.schedule().getId(), o.date());
        cancelled.add(change(o, note));
    }

    private static Change change(Occurrence occurrence, String note) {
        var schedule = occurrence.schedule();
        var load = schedule.getTeacherLoad();
        return new Change(load.getId(), load.getGroup().getName(), load.getDiscipline().getName(),
                teacherName(load), occurrence.date(), GenerationGrid.pairIndex(schedule.getStartTime()) + 1,
                schedule.getClassroom(), note);
    }

    private static boolean isAbsent(List<SickLeave> leaves, Long teacherId, LocalDate date) {
        if (teacherId == null) return false;
        return leaves.stream().anyMatch(s -> s.getTeacher() != null && teacherId.equals(s.getTeacher().getId())
                && !date.isBefore(s.getStartDate()) && !date.isAfter(s.getEndDate()));
    }

    private static String teacherName(TeacherLoad load) {
        return load.getTeacher() != null ? load.getTeacher().getFullName() : "Не назначен";
    }

    private static int nz(Integer v) {
        return v == null ? 0 : v;
    }
}

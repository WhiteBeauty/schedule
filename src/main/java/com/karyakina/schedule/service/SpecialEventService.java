package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.*;
import com.karyakina.schedule.dto.SpecialEventDtos;
import com.karyakina.schedule.repository.*;
import com.karyakina.schedule.service.generator.GenerationGrid;
import com.karyakina.schedule.util.AcademicYearUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class SpecialEventService {

    private final SpecialEventRepository specialEventRepository;
    private final ScheduleRepository scheduleRepository;
    private final StudyGroupRepository groupRepository;
    private final DisciplineRepository disciplineRepository;
    private final TeacherLoadRepository loadRepository;
    private final ClassroomRepository classroomRepository;
    private final LessonInstanceService lessonInstanceService;
    private final LessonInstanceRepository lessonInstanceRepository;
    private final UnresolvedRescheduleRepository unresolvedRescheduleRepository;
    private final NotificationService notifications;
    private final CalendarSlotFinder slotFinder;
    private final HoursRecalculationService hoursRecalculationService;
    private final SubstitutionRequestRepository substitutionRequestRepository;

    public record LoadOption(Long id, Long disciplineId, String discipline, String teacher, SpecialEvent.Type blockType,
                             int firstSemesterHours, int secondSemesterHours) {}

    @Transactional(readOnly = true)
    public List<LoadOption> loadOptions(Long groupId, int year) {
        return loadRepository.findByGroupId(groupId).stream()
                .filter(l -> Integer.valueOf(year).equals(l.getAcademicYear()) && l.getTeacher() != null && !Boolean.TRUE.equals(l.getOverload()))
                .map(l -> new LoadOption(l.getId(), l.getDiscipline().getId(), l.getDiscipline().getName(), l.getTeacher().getFullName(),
                        SpecialEvent.Type.forBlockDiscipline(l.getDiscipline().getName()), l.getFirstSemesterHours(), l.getSecondSemesterHours()))
                .sorted(java.util.Comparator.comparing(LoadOption::discipline).thenComparing(LoadOption::teacher)).toList();
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public SpecialEventDtos.Result assignEvent(SpecialEvent.Type type, Long groupId, Long disciplineId,
                                               Long teacherLoadId, LocalDate startDate, LocalDate endDate,
                                               Integer academicYear, String adminName) {
        if (endDate.isBefore(startDate)) {
            throw new IllegalArgumentException("Дата окончания раньше даты начала");
        }
        StudyGroup group = groupRepository.findById(groupId)
                .orElseThrow(() -> new IllegalArgumentException("Группа не найдена: " + groupId));
        Discipline discipline = disciplineId != null ? disciplineRepository.findById(disciplineId).orElse(null) : null;
        TeacherLoad ownLoad = teacherLoadId == null ? null : loadRepository.findById(teacherLoadId)
                .orElseThrow(() -> new IllegalArgumentException("Выбранная нагрузка не найдена"));
        if (ownLoad != null) {
            int term = AcademicYearUtil.semesterOfDate(startDate);
            if (!groupId.equals(ownLoad.getGroup().getId()) || !academicYear.equals(ownLoad.getAcademicYear())
                    || academicYear != AcademicYearUtil.academicYearOf(startDate) || academicYear != AcademicYearUtil.academicYearOf(endDate)
                    || term == 0 || term != AcademicYearUtil.semesterOfDate(endDate)) {
                throw new IllegalArgumentException("Проверьте группу, учебный год и семестр выбранной нагрузки");
            }
            if ((term == 1 ? ownLoad.getFirstSemesterHours() : ownLoad.getSecondSemesterHours()) <= 0) {
                throw new IllegalArgumentException("У выбранной нагрузки нет часов в этом семестре");
            }
            if (disciplineId != null && !disciplineId.equals(ownLoad.getDiscipline().getId())) {
                throw new IllegalArgumentException("Выбранная нагрузка относится к другой дисциплине");
            }
            discipline = ownLoad.getDiscipline();
        }

        List<SpecialEvent> groupEvents = specialEventRepository.findByGroupIdAndAcademicYear(groupId, academicYear);
        SpecialEvent overlapping = groupEvents.stream()
                .filter(e -> !e.getEndDate().isBefore(startDate) && !e.getStartDate().isAfter(endDate))
                .findFirst().orElse(null);
        if (overlapping != null) {
            throw new IllegalArgumentException("У группы «" + group.getName() + "» уже назначено «"
                    + typeLabel(overlapping.getType()) + "» на "
                    + (overlapping.getStartDate().equals(overlapping.getEndDate())
                            ? overlapping.getStartDate().toString()
                            : overlapping.getStartDate() + " — " + overlapping.getEndDate())
                    + ". Сначала отмените его, если нужно назначить другое событие на эти даты.");
        }

        SpecialEvent event = SpecialEvent.builder()
                .group(group)
                .type(type)
                .discipline(discipline)
                .teacherLoad(ownLoad)
                .startDate(startDate)
                .endDate(endDate)
                .academicYear(academicYear)
                .createdBy(adminName)
                .note(buildNote(type, discipline))
                .build();
        final SpecialEvent savedEvent = specialEventRepository.save(event);

        List<SpecialEventDtos.MovedPair> moved = new ArrayList<>();
        List<SpecialEventDtos.UnresolvedConflict> unresolved = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        displace(savedEvent, startDate, endDate, adminName, moved, unresolved, warnings);
        coverByRecalculation(academicYear, unresolved, warnings);

        log.info("Событие {} «{}» для группы {} ({} — {}): перенесено {}, в «облако» {}, предупреждений {}",
                savedEvent.getId(), typeLabel(type), group.getName(), startDate, endDate, moved.size(),
                unresolved.size(), warnings.size());
        unresolved.forEach(u -> log.info("Событие {}: не перенесена «{}» от {} {} — {}", savedEvent.getId(),
                u.getDisciplineName(), u.getOriginalDate(), u.getOriginalStartTime(), u.getReason()));
        warnings.forEach(w -> log.info("Событие {}: {}", savedEvent.getId(), w));
        return SpecialEventDtos.Result.builder()
                .eventId(savedEvent.getId())
                .type(type.name())
                .typeLabel(typeLabel(type))
                .groupName(group.getName())
                .disciplineName(discipline != null ? discipline.getName() : null)
                .startDate(startDate)
                .endDate(endDate)
                .moved(moved)
                .unresolved(unresolved)
                .warnings(warnings)
                .build();
    }

    // в дни экзамена или практики у группы пар нет
    private void displace(SpecialEvent event, LocalDate startDate, LocalDate endDate, String changedBy,
                          List<SpecialEventDtos.MovedPair> moved, List<SpecialEventDtos.UnresolvedConflict> unresolved,
                          List<String> warnings) {
        StudyGroup group = event.getGroup();
        Long groupId = group.getId();
        int academicYear = event.getAcademicYear();
        Long ownLoadId = event.getTeacherLoad() != null ? event.getTeacherLoad().getId() : null;
        LocalDate today = LocalDate.now();
        CalendarSlotFinder.Calendar calendar = slotFinder.open(academicYear, startDate,
                AcademicYearUtil.semesterEnd(2, academicYear));
        int weekCap = CalendarSlotFinder.weekCap(group);

        for (LocalDate date = startDate; !date.isAfter(endDate); date = date.plusDays(1)) {
            if (!AcademicYearUtil.isWorkDay(date) || AcademicYearUtil.isVacation(date)) continue;
            int semester = AcademicYearUtil.semesterOfDate(date);
            if (semester == 0) continue;
            final LocalDate currentDate = date;

            List<LessonInstance> dayConflicts = lessonInstanceService.generateInstancesForDate(date, academicYear)
                    .stream()
                    .filter(li -> li.getSchedule() != null && li.getSchedule().getTeacherLoad() != null)
                    .filter(li -> li.getStatus() == LessonInstance.Status.PLANNED
                            || li.getStatus() == LessonInstance.Status.CONFIRMED
                            || li.getStatus() == LessonInstance.Status.REPLACED)
                    .filter(li -> {
                        TeacherLoad l = li.getSchedule().getTeacherLoad();
                        return l.getGroup() != null && l.getGroup().getId().equals(groupId);
                    })
                    .sorted(java.util.Comparator.comparing(li -> li.getSchedule().getStartTime()))
                    .toList();

            for (LessonInstance li : dayConflicts) {
                Schedule s = li.getSchedule();
                TeacherLoad load = s.getTeacherLoad();
                LessonInstance cancelled = lessonInstanceService.cancelInstance(li.getId(), event.getNote(), changedBy);
                cancelled.setCancelledBySpecialEventId(event.getId());
                lessonInstanceRepository.save(cancelled);
                calendar.release(s.getId(), currentDate);
                if (ownLoadId != null && ownLoadId.equals(load.getId())) continue;
                if (currentDate.isBefore(today)) continue;

                Long teacherId = load.getTeacher() != null ? load.getTeacher().getId() : null;
                CalendarSlotFinder.Outcome outcome = calendar.find(new CalendarSlotFinder.Request(load, teacherId,
                        currentDate.with(DayOfWeek.MONDAY), AcademicYearUtil.semesterEnd(semester, academicYear), semester,
                        s.getClassroom(), GenerationGrid.pairIndex(s.getStartTime())));

                String teacherName = load.getTeacher() != null ? load.getTeacher().getFullName() : "Не назначен";
                String dayName = GenerationGrid.dayName(GenerationGrid.dayIndex(currentDate.getDayOfWeek()));
                if (!outcome.found()) {
                    String reason = "Не нашлось свободного слота до конца семестра: "
                            + outcome.diagnostics().describe(weekCap) + ".";
                    unresolved.add(SpecialEventDtos.UnresolvedConflict.builder()
                            .teacherLoadId(load.getId())
                            .disciplineName(load.getDiscipline().getName())
                            .teacherName(teacherName)
                            .originalDate(currentDate)
                            .originalDayOfWeek(dayName)
                            .originalStartTime(s.getStartTime())
                            .reason(reason)
                            .build());
                    unresolvedRescheduleRepository.save(UnresolvedReschedule.builder()
                            .specialEventId(event.getId())
                            .teacherLoadId(load.getId())
                            .groupId(groupId)
                            .groupName(group.getName())
                            .disciplineName(load.getDiscipline().getName())
                            .teacherName(teacherName)
                            .originalDate(currentDate)
                            .originalDayOfWeek(dayName)
                            .originalStartTime(s.getStartTime())
                            .hours(li.getDurationHours())
                            .reason(reason)
                            .academicYear(academicYear)
                            .semester(semester)
                            .build());
                    continue;
                }
                CalendarSlotFinder.Slot slot = outcome.slot();
                Schedule movedRow = scheduleRepository.save(Schedule.builder()
                        .teacherLoad(load)
                        .dayOfWeek(slot.date().getDayOfWeek())
                        .startTime(GenerationGrid.start(slot.pairIdx()))
                        .endTime(GenerationGrid.endForHours(slot.pairIdx(), li.getDurationHours()))
                        .classroom(slot.room())
                        .academicWeek(slot.week())
                        .academicYear(academicYear)
                        .semester(semester)
                        .rescheduledFromDate(currentDate)
                        .rescheduledReason(typeLabel(event.getType()))
                        .specialEventId(event.getId())
                        .build());
                calendar.occupy(slot, load, teacherId, movedRow.getId());
                if (slot.createsWindow()) {
                    warnings.add("Окно у группы " + group.getName() + " · " + slot.date()
                            + ". Для переноса занятия не нашлось места без окна.");
                }

                notifyEventMove(movedRow, currentDate, s.getStartTime(), slot.date(), event);
                moved.add(SpecialEventDtos.MovedPair.builder()
                        .scheduleId(movedRow.getId())
                        .teacherLoadId(load.getId())
                        .disciplineName(load.getDiscipline().getName())
                        .teacherName(teacherName)
                        .fromDate(currentDate)
                        .fromDayOfWeek(dayName)
                        .fromStartTime(s.getStartTime())
                        .toDate(slot.date())
                        .toDayOfWeek(GenerationGrid.dayName(GenerationGrid.dayIndex(slot.date().getDayOfWeek())))
                        .toStartTime(movedRow.getStartTime())
                        .toEndTime(movedRow.getEndTime())
                        .classroom(slot.room())
                        .build());
            }
        }
    }

    private void coverByRecalculation(int academicYear, List<SpecialEventDtos.UnresolvedConflict> unresolved,
                                      List<String> warnings) {
        if (unresolved.isEmpty()) return;
        java.util.Map<Integer, java.util.Set<Long>> loadsBySemester = new java.util.HashMap<>();
        for (SpecialEventDtos.UnresolvedConflict u : unresolved) {
            int sem = AcademicYearUtil.semesterOfDate(u.getOriginalDate());
            if (sem > 0) loadsBySemester.computeIfAbsent(sem, k -> new java.util.HashSet<>()).add(u.getTeacherLoadId());
        }
        java.util.Set<Long> stillUncovered = new java.util.HashSet<>();
        for (var e : loadsBySemester.entrySet()) {
            try {
                HoursRecalculationService.Result r = hoursRecalculationService.recalculate(academicYear, e.getKey(),
                        e.getValue(), false);
                stillUncovered.addAll(r.uncoveredLoadIds());
                if (!r.added().isEmpty() || !r.cancelled().isEmpty()) {
                    warnings.add("Пересчёт часов: добавлено пар " + r.added().size() + ", снято лишних "
                            + r.cancelled().size() + ".");
                }
            } catch (Exception ex) {
                log.warn("Пересчёт часов после события не выполнен: {}", ex.getMessage());
                stillUncovered.addAll(e.getValue());
            }
        }
        int before = unresolved.size();
        unresolved.removeIf(u -> !stillUncovered.contains(u.getTeacherLoadId()));
        if (before > unresolved.size()) {
            warnings.add("Часы " + (before - unresolved.size()) + " пар(ы) покрыты пересчётом до конца семестра.");
        }
    }

    // после генерации снимаем пары с дней экзаменов и практик
    @ScheduleWriteLock.Guarded
    @Transactional
    public int reapplyEvents(int academicYear, int semester, LocalDate today) {
        LocalDate semesterStart = AcademicYearUtil.semesterStart(semester, academicYear);
        LocalDate semesterEnd = AcademicYearUtil.semesterEnd(semester, academicYear);
        LocalDate from = today.isAfter(semesterStart) ? today : semesterStart;
        List<SpecialEventDtos.MovedPair> moved = new ArrayList<>();
        if (from.isAfter(semesterEnd)) return 0;
        for (SpecialEvent event : specialEventRepository.findByAcademicYearAndStartDateLessThanEqualAndEndDateGreaterThanEqual(
                academicYear, semesterEnd, from)) {
            if (event.getGroup() == null) continue;
            LocalDate start = event.getStartDate().isAfter(from) ? event.getStartDate() : from;
            LocalDate end = event.getEndDate().isBefore(semesterEnd) ? event.getEndDate() : semesterEnd;
            displace(event, start, end, "system:events", moved, new ArrayList<>(), new ArrayList<>());
        }
        return moved.size();
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public Schedule resolveManually(Long eventId, Long teacherLoadId, LocalDate fromDate, LocalDate toDate,
                                    int pairIdx, String classroom) {
        SpecialEvent event = specialEventRepository.findById(eventId)
                .orElseThrow(() -> new IllegalArgumentException("Событие не найдено: " + eventId));
        TeacherLoad load = loadRepository.findById(teacherLoadId)
                .orElseThrow(() -> new IllegalArgumentException("Нагрузка не найдена: " + teacherLoadId));
        if (pairIdx < 0 || pairIdx >= GenerationGrid.pairsPerDay()) {
            throw new IllegalArgumentException("Неверный номер пары: " + (pairIdx + 1));
        }
        if (toDate == null || !AcademicYearUtil.isWorkDay(toDate) || AcademicYearUtil.isVacation(toDate)) {
            throw new IllegalStateException(toDate + " — выходной, праздник или каникулы.");
        }
        int academicYear = event.getAcademicYear();
        int week = AcademicYearUtil.academicWeek(toDate, academicYear);
        int semester = AcademicYearUtil.semesterOfDate(toDate);
        var pending = unresolvedRescheduleRepository.findByAcademicYearOrderByOriginalDateAsc(academicYear).stream()
                .filter(u -> eventId.equals(u.getSpecialEventId()) && teacherLoadId.equals(u.getTeacherLoadId())
                        && (fromDate == null || fromDate.equals(u.getOriginalDate()))).toList();
        if (pending.isEmpty() || (fromDate == null && pending.size() != 1)) {
            throw new IllegalStateException("Выберите исходную пару из списка нерешённых переносов");
        }
        var source = pending.get(0);
        if (AcademicYearUtil.academicYearOf(toDate) != academicYear || !source.belongsTo(semester)
                || source.getOriginalDate() == null || AcademicYearUtil.semesterOfDate(source.getOriginalDate()) != semester) {
            throw new IllegalStateException("Перенос между семестрами запрещён");
        }

        CalendarSlotFinder.Calendar calendar = slotFinder.open(academicYear, toDate, toDate);
        Long teacherId = load.getTeacher() != null ? load.getTeacher().getId() : null;
        Long groupId = load.getGroup() != null ? load.getGroup().getId() : null;
        if (groupId != null && calendar.isGroupBlocked(groupId, toDate)) {
            throw new IllegalStateException("У группы в этот день экзамен или практика.");
        }
        if (groupId != null) {
            var group = load.getGroup();
            var pairs = calendar.pairsOfGroup(groupId, toDate);
            if (pairs.contains(pairIdx)) throw new IllegalStateException("У группы уже есть пара в это время.");
            if (calendar.groupDayCount(groupId, toDate) >= GenerationGrid.MAX_GROUP_PAIRS_PER_DAY) {
                throw new IllegalStateException("У группы может быть не больше четырёх пар в день");
            }
            if (calendar.groupWeekCount(groupId, toDate) >= CalendarSlotFinder.weekCap(group)) {
                throw new IllegalStateException("Достигнут недельный лимит группы");
            }
            int lunch = calendar.lunchSlots(group);
            if ((lunch & (1 << pairIdx)) != 0) throw new IllegalStateException("Выбранное время пересекается с обедом группы");

        }
        if (calendar.isTeacherBusy(teacherId, toDate, pairIdx)) {
            throw new IllegalStateException("Преподаватель уже занят в это время (" + toDate + ", "
                    + (pairIdx + 1) + "-я пара).");
        }
        if (calendar.isTeacherAbsent(teacherId, toDate)) {
            throw new IllegalStateException("Преподаватель в этот день отсутствует (больничный).");
        }
        if (classroom != null && !classroom.isBlank() && calendar.isRoomBusy(classroom, toDate, pairIdx)) {
            throw new IllegalStateException("Аудитория " + classroom + " уже занята в это время.");
        }

        Schedule schedule = scheduleRepository.save(Schedule.builder()
                .teacherLoad(load)
                .dayOfWeek(toDate.getDayOfWeek())
                .startTime(GenerationGrid.start(pairIdx))
                .endTime(GenerationGrid.endForHours(pairIdx, source.getHours() == null ? 2 : source.getHours()))
                .classroom(classroom)
                .academicWeek(week)
                .academicYear(academicYear)
                .semester(semester == 0 ? null : semester)
                .rescheduledFromDate(source.getOriginalDate())
                .rescheduledReason(typeLabel(event.getType()))
                .specialEventId(event.getId())
                .build());

        notifyEventMove(schedule, source.getOriginalDate(), source.getOriginalStartTime(), toDate, event);
        unresolvedRescheduleRepository.delete(source);
        return schedule;
    }

    private void notifyEventMove(Schedule row, LocalDate before, LocalTime start, LocalDate after, SpecialEvent event) {
        TeacherLoad load = row.getTeacherLoad();
        if (load.getTeacher() == null) return;
        notifications.notifyTeacher(load.getTeacher(), com.karyakina.schedule.domain.Notification.Type.SCHEDULE_CHANGED, "Перенос занятия",
                load.getDiscipline().getName() + " · " + load.getGroup().getName() + ". Было " + before + (start == null ? "" : " " + start)
                + ". Стало " + after + " " + row.getStartTime() + ", ауд. " + row.getClassroom()
                + ". Причина — " + typeLabel(event.getType()) + (event.getNote() == null ? "" : ". " + event.getNote()), null, "/schedule", false);
    }

    public List<SpecialEvent> findForGroup(Long groupId, Integer academicYear) {
        return specialEventRepository.findByGroupIdAndAcademicYear(groupId, academicYear);
    }

    @Transactional(readOnly = true)
    public List<SpecialEventDtos.UnresolvedRow> findUnresolved(int academicYear) {
        var items = unresolvedRescheduleRepository.findByAcademicYearOrderByOriginalDateAsc(academicYear);
        var undatedLoadIds = items.stream().filter(item -> item.getSemester() == null && item.getOriginalDate() == null)
                .map(UnresolvedReschedule::getTeacherLoadId).filter(Objects::nonNull).collect(Collectors.toSet());
        var loads = loadRepository.findAllById(undatedLoadIds).stream()
                .filter(load -> Integer.valueOf(academicYear).equals(load.getAcademicYear()))
                .collect(Collectors.toMap(TeacherLoad::getId, Function.identity()));
        return items.stream().map(item -> {
            TeacherLoad load = item.getTeacherLoadId() == null ? null : loads.get(item.getTeacherLoadId());
            Integer semester = null;
            if (item.belongsTo(1, load)) semester = 1;
            else if (item.belongsTo(2, load)) semester = 2;
            return SpecialEventDtos.UnresolvedRow.from(item, semester);
        }).toList();
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void dismissUnresolved(Long id) {
        unresolvedRescheduleRepository.deleteById(id);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void deleteEvent(Long eventId) {
        SpecialEvent event = specialEventRepository.findById(eventId)
                .orElseThrow(() -> new IllegalArgumentException("Событие не найдено: " + eventId));

        List<LessonInstance> cancelledByThis = lessonInstanceRepository.findByCancelledBySpecialEventId(eventId);
        for (LessonInstance li : cancelledByThis) {
            li.setStatus(LessonInstance.Status.PLANNED);
            li.setCancelledAt(null);
            li.setNote(null);
            li.setCancelledBySpecialEventId(null);
            lessonInstanceRepository.save(li);
        }

        List<Schedule> movedByThis = scheduleRepository.findBySpecialEventId(eventId);
        if (!movedByThis.isEmpty()) {
            List<LessonInstance> movedInstances = lessonInstanceRepository.findByScheduleIdIn(
                    movedByThis.stream().map(Schedule::getId).toList());
            for (LessonInstance li : movedInstances) {
                lessonInstanceService.revertHoursBeforeDelete(li, "Событие отменено");
            }
            substitutionRequestRepository.deleteByLessonInstanceIdIn(movedInstances.stream().map(LessonInstance::getId).toList());
            lessonInstanceRepository.deleteAll(movedInstances);
        }
        scheduleRepository.deleteAll(movedByThis);

        unresolvedRescheduleRepository.deleteBySpecialEventId(eventId);

        specialEventRepository.delete(event);
    }

    private String buildNote(SpecialEvent.Type type, Discipline discipline) {
        return switch (type) {
            case EXAM -> "Экзамен" + (discipline != null ? ": " + discipline.getName() : "");
            case PRODUCTION_PRACTICE -> "Производственная практика";
            case STUDY_PRACTICE -> "Учебная практика";
            case DRIVING -> "Вождение";
        };
    }

    private String typeLabel(SpecialEvent.Type type) {
        return switch (type) {
            case EXAM -> "Экзамен";
            case PRODUCTION_PRACTICE -> "Производственная практика";
            case STUDY_PRACTICE -> "Учебная практика";
            case DRIVING -> "Вождение";
        };
    }
}

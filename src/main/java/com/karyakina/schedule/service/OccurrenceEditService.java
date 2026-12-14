package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.*;
import com.karyakina.schedule.dto.MonthLessonDto;
import com.karyakina.schedule.repository.*;
import com.karyakina.schedule.service.generator.GenerationGrid;
import com.karyakina.schedule.service.generator.TeacherAvailability;
import com.karyakina.schedule.util.AcademicYearUtil;
import com.karyakina.schedule.util.ScheduleOccurrence;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class OccurrenceEditService {
    private final MonthScheduleService calendar;
    private final ScheduleRepository schedules;
    private final LessonInstanceRepository instances;
    private final LessonInstanceService journal;
    private final SubstitutionRequestRepository offers;
    private final ClassroomRepository rooms;
    private final SickLeaveRepository absences;
    private final SpecialEventRepository events;
    private final MonthlyRecordService monthly;
    private final SettingsService settings;
    private final NotificationService notifications;

    public record Move(Long scheduleId, LocalDate from, LocalDate to, LocalTime start, String room, Long swapId, String reason) {
        public Move(Long scheduleId, LocalDate from, LocalDate to, LocalTime start, String room, Long swapId) {
            this(scheduleId, from, to, start, room, swapId, null);
        }
    }
    public record Slot(Long id, LocalDate date, LocalTime start, LocalTime end, String room, Long groupId,
                       String group, Long teacherId, String teacher, String discipline, String status) {
        static Slot of(MonthLessonDto l) {
            return new Slot(l.scheduleId(), l.date(), LocalTime.parse(l.startTime()), LocalTime.parse(l.endTime()),
                    l.classroom(), l.groupId(), l.groupName(), l.actualTeacherId(), l.actualTeacherName(), l.disciplineName(), l.status());
        }

        Slot moveTo(LocalDate day, LocalTime time, String classroom) {
            int oldIndex = GenerationGrid.pairIndex(start);
            int newIndex = GenerationGrid.pairIndex(time);
            LocalTime finish = oldIndex >= 0 && newIndex >= 0 && end.equals(GenerationGrid.end(oldIndex))
                    ? GenerationGrid.end(newIndex) : time.plus(Duration.between(start, end));
            return new Slot(id, day, time, finish, classroom.trim(), groupId, group, teacherId, teacher, discipline, status);
        }
    }
    public record Change(Slot before, Slot after) {}
    public record Gap(String person, int before, int after) {}
    public record GroupGap(String group, LocalDate date, int before, int after) {}
    public record Preview(List<Change> changes, List<Gap> gaps, List<GroupGap> groupGaps, String version) {}

    public Preview preview(Move move) {
        if (move == null || move.from() == null || move.to() == null || move.scheduleId() == null
                || move.start() == null || move.room() == null || move.room().isBlank() || move.room().length() > 120) {
            throw new IllegalArgumentException("Укажите пару, дату, время и аудиторию");
        }
        int year = AcademicYearUtil.academicYearOf(move.from());
        int sem = AcademicYearUtil.semesterOfDate(move.from());
        if (sem == 0 || !AcademicYearUtil.isWorkDay(move.to()) || AcademicYearUtil.isVacation(move.to())
                || AcademicYearUtil.academicYearOf(move.to()) != year || AcademicYearUtil.semesterOfDate(move.to()) != sem) {
            throw new IllegalArgumentException("Выберите учебный день того же семестра");
        }
        LocalDate monday = move.from().with(DayOfWeek.MONDAY);
        List<Slot> before = new ArrayList<>(week(monday, year));
        LocalDate otherWeek = move.to().with(DayOfWeek.MONDAY);
        if (!monday.equals(otherWeek)) before.addAll(week(otherWeek, year));
        Slot source = find(before, move.scheduleId(), move.from());
        Slot target = source.moveTo(move.to(), move.start(), move.room());
        if (source.equals(target)) throw new IllegalArgumentException("Выберите другое время или аудиторию");
        List<Change> changes = new ArrayList<>();
        changes.add(new Change(source, target));
        if (move.swapId() != null) {
            Slot other = find(before, move.swapId(), move.to());
            if (other.equals(source) || !other.groupId().equals(source.groupId()) || !other.start().equals(move.start())
                    || !other.room().equalsIgnoreCase(move.room())) throw new IllegalArgumentException("Ячейка обмена изменилась");
            changes.add(new Change(other, other.moveTo(source.date(), source.start(), source.room())));
        }
        List<Slot> after = new ArrayList<>(before);
        changes.forEach(change -> after.remove(change.before()));
        for (Change change : changes) {
            validate(change, after, year);
            after.add(change.after());
        }
        List<GroupGap> groupGaps = groupDayImpact(source, target, before, after);
        List<Gap> gaps = new ArrayList<>();
        Set<Long> teachers = new HashSet<>();
        for (Change change : changes) {
            Slot s = change.before();
            if (teachers.add(s.teacherId())) gaps.add(new Gap(s.teacher(), gaps(before, s.teacherId()), gaps(after, s.teacherId())));
        }
        String version = UUID.nameUUIDFromBytes((changes.toString() + gaps + groupGaps).getBytes(StandardCharsets.UTF_8)).toString();
        return new Preview(List.copyOf(changes), List.copyOf(gaps), groupGaps, version);
    }

    private List<GroupGap> groupDayImpact(Slot source, Slot target, List<Slot> before, List<Slot> after) {
        var group = schedules.findById(source.id()).orElseThrow().getTeacherLoad().getGroup();
        LocalTime[] lunch = group.getLunchStart() != null && group.getLunchEnd() != null
                ? new LocalTime[]{group.getLunchStart(), group.getLunchEnd()} : settings.getGlobalLunchWindow();
        int lunchSlots = lunch == null ? 0 : GenerationGrid.slotsBetween(lunch[0], lunch[1]);
        List<GroupGap> impact = new ArrayList<>();
        for (LocalDate day : List.of(source.date(), target.date()).stream().distinct().toList()) {
            var oldDay = before.stream().filter(slot -> group.getId().equals(slot.groupId()) && day.equals(slot.date())).toList();
            var newDay = after.stream().filter(slot -> group.getId().equals(slot.groupId()) && day.equals(slot.date())).toList();
            int oldSlots = groupSlots(oldDay);
            int newSlots = groupSlots(newDay);
            if (newDay.size() > GenerationGrid.MAX_GROUP_PAIRS_PER_DAY
                    && (newDay.size() > oldDay.size() || newSlots != oldSlots)) {
                throw new IllegalArgumentException("У группы может быть не больше четырёх пар в день");
            }
            int oldWindows = GenerationGrid.windows(oldSlots, lunchSlots);
            int newWindows = GenerationGrid.windows(newSlots, lunchSlots);
            if ((newWindows & ~oldWindows) != 0) {
                impact.add(new GroupGap(group.getName(), day, Integer.bitCount(oldWindows), Integer.bitCount(newWindows)));
            }
        }
        return List.copyOf(impact);
    }

    private static int groupSlots(List<Slot> slots) {
        int mask = 0;
        for (Slot slot : slots) mask |= GenerationGrid.slotsBetween(slot.start(), slot.end());
        return mask;
    }

    private List<Slot> week(LocalDate monday, int year) {
        return calendar.getRange(monday, monday.plusDays(6), year, null, null, false).lessons().stream().map(Slot::of).toList();
    }

    private Slot find(List<Slot> slots, Long id, LocalDate date) {
        return slots.stream().filter(s -> s.id().equals(id) && s.date().equals(date)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Пара уже снята или перенесена"));
    }

    private void validate(Change change, List<Slot> remaining, int year) {
        Slot old = change.before(), next = change.after();
        boolean roomOnly = old.date().equals(next.date()) && old.start().equals(next.start());
        LocalDateTime now = LocalDateTime.now();
        if ((!old.status().equals("PLANNED") && !(roomOnly && old.status().equals("REPLACED"))) || !old.date().atTime(roomOnly ? old.end() : old.start()).isAfter(now)
                || !next.date().atTime(roomOnly ? next.end() : next.start()).isAfter(now)) {
            throw new IllegalArgumentException("Можно менять только предстоящую пару или аудиторию текущей пары");
        }
        if (!next.start().isBefore(next.end())) throw new IllegalArgumentException("Неверный интервал времени");
        instances.findByScheduleIdAndLessonDate(old.id(), old.date()).ifPresent(i -> {
            if (!roomOnly && offers.findByLessonInstanceIdOrderByPriorityRankAsc(i.getId()).stream()
                    .anyMatch(r -> r.getStatus() == SubstitutionRequest.Status.PENDING)) {
                throw new IllegalArgumentException("По паре открыта заявка на замену");
            }
        });
        TeacherLoad load = schedules.findById(old.id()).orElseThrow().getTeacherLoad();
        if (load.getTeacher() == null) throw new IllegalArgumentException("У пары нет преподавателя");
        if (!roomOnly && !absences.findByTeacherIdAndDateRange(next.teacherId(), next.date()).isEmpty()) {
            throw new IllegalArgumentException("Преподаватель отсутствует");
        }
        Classroom room = rooms.findByNameIgnoreCase(next.room()).orElse(null);
        if (room == null && !next.room().equalsIgnoreCase(old.room())) throw new IllegalArgumentException("Аудитория не найдена");
        if (room != null && ((room.getCapacity() != null && load.getGroup().getStudentCount() != null
                && room.getCapacity() < load.getGroup().getStudentCount()) || (!room.getAllowedDisciplines().isEmpty()
                && room.getAllowedDisciplines().stream().noneMatch(next.discipline()::equalsIgnoreCase)))) {
            throw new IllegalArgumentException("Аудитория не подходит для этой группы или дисциплины");
        }
        LocalDate monday = next.date().with(DayOfWeek.MONDAY);
        boolean[] days = new boolean[GenerationGrid.days()];
        int groupWeek = 0;
        int teacherDay = 0;
        for (Slot slot : remaining) {
            if (!slot.date().with(DayOfWeek.MONDAY).equals(monday)) continue;
            if (slot.groupId().equals(next.groupId())) groupWeek++;
            if (slot.date().equals(next.date()) && Objects.equals(slot.teacherId(), next.teacherId())) teacherDay++;
            int day = GenerationGrid.dayIndex(slot.date().getDayOfWeek());
            if (Objects.equals(slot.teacherId(), next.teacherId()) && day >= 0) days[day] = true;
            if (slot.date().equals(next.date()) && ScheduleOccurrence.overlaps(next.start(), next.end(), slot.start(), slot.end())
                    && (slot.groupId().equals(next.groupId()) || Objects.equals(slot.teacherId(), next.teacherId())
                    || next.room().equalsIgnoreCase(slot.room()))) throw new IllegalArgumentException("Группа, преподаватель или аудитория заняты");
        }
        if (roomOnly) return;
        if (events.findByAcademicYear(year).stream().anyMatch(e -> e.getGroup().getId().equals(next.groupId())
                && !next.date().isBefore(e.getStartDate()) && !next.date().isAfter(e.getEndDate()))) {
            throw new IllegalArgumentException("На эту дату у группы назначен экзамен или практика");
        }
        LocalTime lunchStart = load.getGroup().getLunchStart(), lunchEnd = load.getGroup().getLunchEnd();
        if (lunchStart == null || lunchEnd == null) {
            LocalTime[] global = settings.getGlobalLunchWindow();
            if (global != null) { lunchStart = global[0]; lunchEnd = global[1]; }
        }
        if (lunchStart != null && lunchEnd != null && ScheduleOccurrence.overlaps(next.start(), next.end(), lunchStart, lunchEnd)) {
            throw new IllegalArgumentException("Выбранное время пересекается с обедом группы");
        }
        if (groupWeek >= CalendarSlotFinder.weekCap(load.getGroup())) throw new IllegalArgumentException("Превышен недельный лимит группы");
        Integer dailyLimit = load.getTeacher().getMaxPairsPerDay();
        if (dailyLimit != null && dailyLimit > 0 && teacherDay >= dailyLimit) throw new IllegalArgumentException("Превышен дневной лимит преподавателя");
        TeacherAvailability availability = TeacherAvailability.of(load.getTeacher());
        int day = GenerationGrid.dayIndex(next.date().getDayOfWeek());
        if (!availability.canUseDay(days, day)) throw new IllegalArgumentException("День недоступен преподавателю");
        for (int i = 0; i < GenerationGrid.pairsPerDay(); i++) {
            if (availability.pairForbidden(i) && ScheduleOccurrence.overlaps(next.start(), next.end(), GenerationGrid.start(i), GenerationGrid.end(i))) {
                throw new IllegalArgumentException("Время недоступно преподавателю");
            }
        }
    }

    static int gaps(List<Slot> slots, Long teacher) {
        Map<LocalDate, BitSet> days = new HashMap<>();
        for (Slot slot : slots) {
            if (!Objects.equals(slot.teacherId(), teacher)) continue;
            BitSet occupied = days.computeIfAbsent(slot.date(), ignored -> new BitSet());
            for (int i = 0; i < GenerationGrid.pairsPerDay(); i++) {
                if (ScheduleOccurrence.overlaps(slot.start(), slot.end(), GenerationGrid.start(i), GenerationGrid.end(i))) occupied.set(i);
            }
        }
        return days.values().stream().filter(b -> !b.isEmpty())
                .mapToInt(b -> b.length() - b.nextSetBit(0) - b.cardinality()).sum();
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public Preview publish(Move move, String expectedVersion, String author) {
        Preview preview = preview(move);
        if (!preview.version().equals(expectedVersion)) throw new IllegalStateException("Расписание изменилось. Откройте сравнение ещё раз");
        String reason = move.reason() == null || move.reason().isBlank()
                ? (move.swapId() == null ? "Корректировка расписания диспетчером" : "Обмен занятиями по решению диспетчера") : move.reason().strip();
        if (reason.length() > 240) throw new IllegalArgumentException("Причина должна быть не длиннее 240 символов");
        Set<Long> loads = new HashSet<>();
        for (Change change : preview.changes()) {
            Slot old = change.before(), next = change.after();
            Schedule source = schedules.findById(old.id()).orElseThrow();
            journal.generateInstancesForDate(old.date(), source.getAcademicYear());
            LessonInstance instance = instances.findByScheduleIdAndLessonDate(old.id(), old.date()).orElseThrow();
            if (old.date().equals(next.date()) && old.start().equals(next.start())) {
                instance.setClassroomOverride(next.room());
            } else {
                journal.cancelInstance(instance.getId(), "Перенесено на " + next.date() + " " + next.start() + ". Причина — " + reason, author);
                schedules.save(source.toBuilder().id(null).dayOfWeek(next.date().getDayOfWeek()).classroom(next.room())
                        .startTime(next.start()).endTime(next.end()).semester(AcademicYearUtil.semesterOfDate(next.date()))
                        .academicWeek(AcademicYearUtil.academicWeek(next.date(), source.getAcademicYear()))
                        .activeFromWeek(null).activeUntilWeek(null).rescheduledFromDate(old.date()).rescheduledReason(reason).build());
                loads.add(source.getTeacherLoad().getId());
            }
            notifications.notifyTeacher(instance.getActualTeacher(), Notification.Type.SCHEDULE_CHANGED,
                    "Изменение занятия", old.discipline() + " · " + old.group() + ". Было " + old.date() + " " + old.start()
                            + ", ауд. " + old.room() + ". Стало " + next.date() + " " + next.start()
                            + ", ауд. " + next.room() + ". Причина — " + reason, null, "/schedule", false);
        }
        loads.forEach(monthly::recalculateHoursForLoad);
        return preview;
    }
}

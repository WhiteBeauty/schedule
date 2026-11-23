package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.*;
import com.karyakina.schedule.dto.MonthLessonDto;
import com.karyakina.schedule.repository.*;
import com.karyakina.schedule.util.AcademicYearUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ScheduleDeskService {
    private final MonthScheduleService calendar;
    private final SubstitutionService substitutions;
    private final LessonInstanceRepository journal;
    private final ScheduleTicketRepository tickets;
    private final OccurrenceEditService editor;

    public record Upcoming(String phase, MonthLessonDto lesson, long seconds) {}
    public record Offer(Long id, LocalDate date, LocalTime start, String groupName, String discipline, String colleague) {}
    public record History(LocalDate date, String colleague, String discipline, boolean helped) {}
    public record Board(List<Offer> offers, List<History> history, long helped, long received) {}
    public record Report(Long scheduleId, LocalDate date, Long groupId, String description) {}

    public List<MonthLessonDto> lessons(Teacher teacher, LocalDate date) {
        return calendar.getRange(date, date, null, teacher.getId(), null, false).lessons().stream()
                .filter(l -> teacher.getId().equals(l.actualTeacherId())).toList();
    }

    public Upcoming upcoming(Teacher teacher, LocalDateTime now) {
        LocalDate today = now.toLocalDate();
        int year = AcademicYearUtil.academicYearOf(today);
        LocalDate end = AcademicYearUtil.semesterEnd(2, year + 1);
        LocalDate from = today;
        while (!from.isAfter(end)) {
            LocalDate to = from.withDayOfMonth(from.lengthOfMonth());
            for (MonthLessonDto l : calendar.getRange(from, to, null, teacher.getId(), null, false).lessons()) {
                if (!teacher.getId().equals(l.actualTeacherId())) continue;
                LocalDateTime finish = l.date().atTime(LocalTime.parse(l.endTime()));
                if (!finish.isAfter(now)) continue;
                LocalDateTime start = l.date().atTime(LocalTime.parse(l.startTime()));
                boolean current = !start.isAfter(now);
                return new Upcoming(current ? "CURRENT" : "NEXT", l, Duration.between(now, current ? finish : start).toSeconds());
            }
            from = to.plusDays(1);
        }
        return new Upcoming("EMPTY", null, 0);
    }

    public Board board(Teacher teacher) {
        Long id = teacher.getId();
        List<Offer> pending = substitutions.findPendingForTeacher(id).stream().map(r -> {
            var i = r.getLessonInstance();
            var load = i.getSchedule().getTeacherLoad();
            return new Offer(r.getId(), i.getLessonDate(), i.getSchedule().getStartTime(), load.getGroup().getName(),
                    load.getDiscipline().getName(), r.getOriginalTeacher().getFullName());
        }).sorted(Comparator.comparing(Offer::date).thenComparing(Offer::start)).toList();
        List<History> history = journal.findByOriginalTeacherIdOrActualTeacherId(id, id).stream()
                .filter(i -> i.getStatus() == LessonInstance.Status.REPLACED && LessonInstanceService.isCredited(i))
                .filter(i -> !i.getActualTeacher().getId().equals(i.getOriginalTeacher().getId()))
                .sorted(Comparator.comparing(LessonInstance::getLessonDate).reversed()).map(i -> {
                    boolean helped = id.equals(i.getActualTeacher().getId());
                    return new History(i.getLessonDate(), (helped ? i.getOriginalTeacher() : i.getActualTeacher()).getFullName(),
                            i.getSchedule().getTeacherLoad().getDiscipline().getName(), helped);
                }).toList();
        long helped = history.stream().filter(History::helped).count();
        return new Board(pending, history, helped, history.size() - helped);
    }

    @Transactional
    public Long report(Report report, Teacher teacher) {
        if (report == null || report.date() == null || report.groupId() == null || report.scheduleId() == null
                || report.description() == null || report.description().isBlank() || report.description().length() > 1000) {
            throw new IllegalArgumentException("Выберите занятие и опишите проблему (до 1000 символов)");
        }
        var lesson = calendar.getRange(report.date(), report.date(), null, teacher == null ? null : teacher.getId(),
                        report.groupId(), false).lessons().stream()
                .filter(l -> l.scheduleId().equals(report.scheduleId()) && (teacher == null || teacher.getId().equals(l.actualTeacherId())))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Занятие не найдено"));
        return tickets.save(ScheduleTicket.builder().scheduleId(lesson.scheduleId()).groupId(lesson.groupId())
                .lessonDate(lesson.date()).discipline(lesson.disciplineName()).groupName(lesson.groupName())
                .classroom(lesson.classroom()).reporter(teacher == null ? "Студент" : teacher.getFullName())
                .description(report.description().trim()).createdAt(LocalDateTime.now()).build()).getId();
    }

    public OccurrenceEditService.Move roomChange(ScheduleTicket ticket, String room) {
        var lesson = calendar.getRange(ticket.getLessonDate(), ticket.getLessonDate(), null, null, ticket.getGroupId(), false)
                .lessons().stream().filter(l -> l.scheduleId().equals(ticket.getScheduleId())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Пара уже перенесена или снята"));
        return new OccurrenceEditService.Move(lesson.scheduleId(), lesson.date(), lesson.date(),
                LocalTime.parse(lesson.startTime()), room, null);
    }

    @Transactional
    public void close(Long id, String room, String version, String author) {
        var ticket = tickets.lockById(id).orElseThrow(() -> new IllegalArgumentException("Обращение не найдено"));
        if (ticket.getClosedAt() != null) return;
        if (room != null && !room.isBlank()) {
            editor.publish(roomChange(ticket, room), version, author);
            ticket.setResolution("Назначена аудитория " + room);
        } else {
            ticket.setResolution("Обработано диспетчером");
        }
        ticket.setClosedAt(LocalDateTime.now());
    }
}

package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.*;
import com.karyakina.schedule.dto.MonthLessonDto;
import com.karyakina.schedule.dto.MonthEventDto;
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

    public record Upcoming(String phase, MonthLessonDto lesson, long seconds, MonthEventDto block) {}
    public record Offer(Long id, LocalDate date, LocalTime start, String groupName, String discipline, String colleague,
                        SubstitutionRequest.Status status) {
        public static Offer from(SubstitutionRequest request) {
            var lesson = request.getLessonInstance();
            var schedule = lesson.getSchedule();
            var load = schedule.getTeacherLoad();
            return new Offer(request.getId(), lesson.getLessonDate(), schedule.getStartTime(), load.getGroup().getName(),
                    load.getDiscipline().getName(), request.getOriginalTeacher().getFullName(), request.getStatus());
        }
    }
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
            var entries = calendar.getRange(from, to, null, teacher.getId(), null, false);
            var lesson = entries.lessons().stream().filter(l -> teacher.getId().equals(l.actualTeacherId()))
                    .filter(l -> l.date().atTime(LocalTime.parse(l.endTime())).isAfter(now)).findFirst().orElse(null);
            var block = entries.events().stream().min(Comparator.comparing(MonthEventDto::startDate)).orElse(null);
            if (block != null && (lesson == null || block.startDate().isBefore(lesson.date()) && lesson.date().isAfter(today))) {
                return new Upcoming(block.startDate().isAfter(today) ? "NEXT_BLOCK" : "CURRENT_BLOCK", null, 0, block);
            }
            if (lesson != null) {
                LocalDateTime start = lesson.date().atTime(LocalTime.parse(lesson.startTime()));
                boolean current = !start.isAfter(now);
                LocalDateTime bell = current ? lesson.date().atTime(LocalTime.parse(lesson.endTime())) : start;
                return new Upcoming(current ? "CURRENT" : "NEXT", lesson, Duration.between(now, bell).toSeconds(), null);
            }
            from = to.plusDays(1);
        }
        return new Upcoming("EMPTY", null, 0, null);
    }

    public Board board(Teacher teacher) {
        Long id = teacher.getId();
        List<Offer> pending = substitutions.findPendingForTeacher(id).stream().map(Offer::from).toList();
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

    @ScheduleWriteLock.Guarded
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
        String reason = "Обращение № " + ticket.getId() + " · " + ticket.getDescription();
        return new OccurrenceEditService.Move(lesson.scheduleId(), lesson.date(), lesson.date(),
                LocalTime.parse(lesson.startTime()), room, null, reason.substring(0, Math.min(reason.length(), 240)));
    }

    @ScheduleWriteLock.Guarded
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

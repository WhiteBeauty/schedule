package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.*;
import com.karyakina.schedule.dto.MonthLessonDto;
import com.karyakina.schedule.repository.*;
import com.karyakina.schedule.service.generator.GenerationGrid;
import com.karyakina.schedule.service.generator.TeacherAvailability;
import com.karyakina.schedule.util.ScheduleOccurrence;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SubstitutionService {

    private final LessonInstanceService lessonInstanceService;
    private final LessonInstanceRepository lessonInstanceRepository;
    private final SubstitutionRequestRepository substitutionRequestRepository;
    private final TeacherRepository teacherRepository;
    private final MonthScheduleService calendar;
    private final NotificationService notificationService;

    private final ScheduleWriteLock writeLock;

    private SubstitutionRequest lockOffer(Long requestId, Teacher teacher) {
        writeLock.holdUntilCommit();
        Long lessonId = substitutionRequestRepository.lessonId(requestId).orElseThrow(() -> new IllegalStateException("Заявка не найдена"));
        lessonInstanceRepository.lockById(lessonId).orElseThrow();
        teacherRepository.lockById(teacher.getId()).orElseThrow();
        SubstitutionRequest offer = substitutionRequestRepository.findById(requestId).orElseThrow();
        if (!offer.getCandidateTeacher().getId().equals(teacher.getId())) throw new IllegalStateException("Заявка недоступна");
        return offer;
    }

    @Transactional
    public SubstitutionRequest acceptSubstitution(Long requestId, Teacher respondingTeacher) {
        SubstitutionRequest request = lockOffer(requestId, respondingTeacher);
        if (request.getStatus() == SubstitutionRequest.Status.ACCEPTED) return request;
        LessonInstance lesson = request.getLessonInstance();
        if (request.getStatus() != SubstitutionRequest.Status.PENDING || !open(lesson)) {
            throw new IllegalStateException("Заявка уже закрыта");
        }
        LocalDate date = lesson.getLessonDate();
        LocalDate monday = date.with(DayOfWeek.MONDAY);
        Teacher candidate = request.getCandidateTeacher();
        var week = calendar.getRange(monday, monday.plusDays(6), lesson.getAcademicYear(), candidate.getId(), null, false).lessons();
        if (lessonInstanceService.isTeacherSickOnDate(candidate.getId(), date) || !canCover(candidate, lesson, week)) {
            throw new IllegalStateException("В это время преподаватель занят или отсутствует");
        }

        lessonInstanceService.replaceInstance(
                request.getLessonInstance().getId(),
                respondingTeacher,
                "Замена по больничному от " + request.getSickLeave().getStartDate(),
                "teacher:" + respondingTeacher.getId());

        request.setStatus(SubstitutionRequest.Status.ACCEPTED);
        request.setRespondedAt(java.time.LocalDateTime.now());
        request = substitutionRequestRepository.save(request);

        for (SubstitutionRequest other : substitutionRequestRepository
                .findByLessonInstanceIdOrderByPriorityRankAsc(request.getLessonInstance().getId())) {
            if (!other.getId().equals(request.getId()) && other.getStatus() == SubstitutionRequest.Status.PENDING) {
                other.setStatus(SubstitutionRequest.Status.EXPIRED);
                substitutionRequestRepository.save(other);
            }
        }

        String msg = respondingTeacher.getFullName() + " заменит " + request.getOriginalTeacher().getFullName()
                + " " + request.getLessonInstance().getLessonDate();

        notificationService.notifyAdmins(
                Notification.Type.SUBSTITUTION_ACCEPTED,
                "Замена подтверждена: " + request.getLessonInstance().getLessonDate(),
                msg,
                request.getId());

        notificationService.notifyTeacher(
                request.getOriginalTeacher(),
                Notification.Type.SUBSTITUTION_ACCEPTED,
                "Замена подтверждена: " + request.getLessonInstance().getLessonDate(),
                msg,
                request.getId());

        return request;
    }

    @Transactional
    public SubstitutionRequest declineSubstitution(Long requestId, Teacher respondingTeacher) {
        SubstitutionRequest request = lockOffer(requestId, respondingTeacher);
        if (request.getStatus() != SubstitutionRequest.Status.PENDING) {
            return request;
        }

        request.setStatus(SubstitutionRequest.Status.DECLINED);
        request.setRespondedAt(java.time.LocalDateTime.now());
        request = substitutionRequestRepository.save(request);

        notificationService.notifyAdmins(
                Notification.Type.SUBSTITUTION_DECLINED,
                "Отказ от замены: " + request.getLessonInstance().getLessonDate(),
                respondingTeacher.getFullName() + " отказался заменить "
                        + request.getOriginalTeacher().getFullName() + ". Другие приглашения остаются открытыми.",
                request.getId());

        return request;
    }

    public List<SubstitutionRequest> findPendingForTeacher(Long teacherId) {
        return substitutionRequestRepository.findByCandidateTeacherIdAndStatus(teacherId, SubstitutionRequest.Status.PENDING)
                .stream().filter(r -> open(r.getLessonInstance())).toList();
    }

    public List<SubstitutionRequest> findAll() {
        return substitutionRequestRepository.findAllByOrderByCreatedAtDesc();
    }

    static boolean open(LessonInstance lesson) {
        return lesson.getStatus() == LessonInstance.Status.PLANNED
                && lesson.getLessonDate().atTime(lesson.getSchedule().getStartTime()).isAfter(java.time.LocalDateTime.now());
    }

    static boolean canCover(Teacher teacher, LessonInstance lesson, List<MonthLessonDto> schedule) {
        LocalDate date = lesson.getLessonDate();
        LocalDate monday = date.with(DayOfWeek.MONDAY);
        LocalDate sunday = monday.plusDays(6);
        var start = lesson.getSchedule().getStartTime();
        var end = lesson.getSchedule().getEndTime();
        var availability = TeacherAvailability.of(teacher);
        int dayIndex = GenerationGrid.dayIndex(date.getDayOfWeek());
        if (dayIndex < 0) return false;
        boolean[] days = new boolean[GenerationGrid.days()];
        int daily = 0;
        for (MonthLessonDto row : schedule) {
            if (!teacher.getId().equals(row.actualTeacherId()) || row.date().isBefore(monday) || row.date().isAfter(sunday)) continue;
            int day = GenerationGrid.dayIndex(row.date().getDayOfWeek());
            if (day >= 0) days[day] = true;
            if (!date.equals(row.date())) continue;
            daily++;
            if (ScheduleOccurrence.overlaps(start, end, java.time.LocalTime.parse(row.startTime()), java.time.LocalTime.parse(row.endTime()))) return false;
        }
        if (teacher.getMaxPairsPerDay() != null && teacher.getMaxPairsPerDay() > 0 && daily >= teacher.getMaxPairsPerDay()) return false;
        for (int i = 0; i < GenerationGrid.pairsPerDay(); i++) {
            if (availability.pairForbidden(i) && ScheduleOccurrence.overlaps(start, end, GenerationGrid.start(i), GenerationGrid.end(i))) return false;
        }
        return availability.canUseDay(days, dayIndex);
    }
}

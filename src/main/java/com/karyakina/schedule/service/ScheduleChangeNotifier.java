package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.Notification;
import com.karyakina.schedule.domain.Schedule;
import com.karyakina.schedule.domain.Teacher;
import com.karyakina.schedule.domain.TeacherLoad;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.TextStyle;
import java.util.Locale;

@Service
@RequiredArgsConstructor
public class ScheduleChangeNotifier {

    private final NotificationService notificationService;
    private static final String SCHEDULE_LINK = "/schedule";

    public void pairCreated(Schedule schedule, String adminName) {
        TeacherLoad load = schedule.getTeacherLoad();
        Teacher teacher = load.getTeacher();
        String message = String.format(
                "Администратор %s добавил вам новую пару «%s» с группой %s: %s, %s, ауд. %s.",
                adminName, load.getDiscipline().getName(), load.getGroup().getName(),
                dayLabel(schedule.getDayOfWeek()), timeLabel(schedule), schedule.getClassroom());

        notificationService.notifyTeacher(teacher, Notification.Type.SCHEDULE_CHANGED,
                "Новая пара в расписании: " + load.getDiscipline().getName(),
                message, null, SCHEDULE_LINK, false);
    }

    public void pairUpdated(Schedule before, Schedule after, String adminName, String reason) {
        TeacherLoad load = after.getTeacherLoad();
        Teacher teacher = load.getTeacher();

        boolean timeChanged = !before.getDayOfWeek().equals(after.getDayOfWeek())
                || !before.getStartTime().equals(after.getStartTime())
                || !before.getEndTime().equals(after.getEndTime()) || !java.util.Objects.equals(before.getAcademicWeek(), after.getAcademicWeek());
        boolean roomChanged = !safeEquals(before.getClassroom(), after.getClassroom());

        if (!timeChanged && !roomChanged) return;

        String message = String.format(
                "Администратор %s перенёс вашу пару «%s» у группы %s с %s %s (ауд. %s) на %s %s (ауд. %s).",
                adminName, load.getDiscipline().getName(), load.getGroup().getName(),
                dayLabel(before.getDayOfWeek()), timeLabel(before), before.getClassroom(),
                dayLabel(after.getDayOfWeek()), timeLabel(after), after.getClassroom());

        if (!java.util.Objects.equals(before.getAcademicWeek(), after.getAcademicWeek())) {
            message += " Неделя: " + (before.getAcademicWeek() == null ? "каждая" : before.getAcademicWeek())
                    + " → " + (after.getAcademicWeek() == null ? "каждая" : after.getAcademicWeek()) + ".";
        }
        message += " Причина — " + (reason == null || reason.isBlank() ? "Корректировка расписания диспетчером" : reason.strip());
        boolean critical = isWithin24Hours(before);

        notificationService.notifyTeacher(teacher, Notification.Type.SCHEDULE_CHANGED,
                "Перенос пары: " + load.getDiscipline().getName(),
                message, null, SCHEDULE_LINK, critical);
    }

    public void pairDeleted(Schedule schedule, String adminName) {
        TeacherLoad load = schedule.getTeacherLoad();
        Teacher teacher = load.getTeacher();
        String message = String.format(
                "Администратор %s отменил вашу пару «%s» у группы %s (%s, %s, ауд. %s).",
                adminName, load.getDiscipline().getName(), load.getGroup().getName(),
                dayLabel(schedule.getDayOfWeek()), timeLabel(schedule), schedule.getClassroom());

        boolean critical = isWithin24Hours(schedule);

        notificationService.notifyTeacher(teacher, Notification.Type.SCHEDULE_CHANGED,
                "Отмена пары: " + load.getDiscipline().getName(),
                message, null, SCHEDULE_LINK, critical);
    }

    public void loadChanged(TeacherLoad load, int oldReadHours, int newReadHours, String adminName) {
        if (oldReadHours == newReadHours) return;
        String message = String.format(
                "Администратор %s скорректировал фактические часы по дисциплине «%s» (группа %s): было %d ч, стало %d ч.",
                adminName, load.getDiscipline().getName(), load.getGroup().getName(), oldReadHours, newReadHours);

        notificationService.notifyTeacher(load.getTeacher(), Notification.Type.LOAD_CHANGED,
                "Корректировка часов: " + load.getDiscipline().getName(),
                message, null, "/time-sync", false);
    }

    private boolean safeEquals(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private String dayLabel(DayOfWeek day) {
        return day.getDisplayName(TextStyle.FULL, new Locale("ru"));
    }

    private String timeLabel(Schedule s) {
        return s.getStartTime() + "–" + s.getEndTime();
    }

    private boolean isWithin24Hours(Schedule schedule) {
        LocalDateTime next = nextOccurrence(schedule);
        if (next == null) return false;
        return LocalDateTime.now().until(next, java.time.temporal.ChronoUnit.HOURS) < 24;
    }

    private LocalDateTime nextOccurrence(Schedule schedule) {
        if (schedule.getDayOfWeek() == null || schedule.getStartTime() == null) return null;
        LocalDate today = LocalDate.now();
        int daysUntil = (schedule.getDayOfWeek().getValue() - today.getDayOfWeek().getValue() + 7) % 7;
        LocalDate candidate = today.plusDays(daysUntil);
        LocalDateTime result = candidate.atTime(schedule.getStartTime());
        if (daysUntil == 0 && result.isBefore(LocalDateTime.now())) {
            result = result.plusDays(7);
        }
        return result;
    }
}

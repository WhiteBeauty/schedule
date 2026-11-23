package com.karyakina.schedule.util;

import com.karyakina.schedule.domain.Schedule;

import java.time.LocalDate;

public final class ScheduleOccurrence {

    private ScheduleOccurrence() {
    }

    public static boolean occursOn(Schedule s, LocalDate date, int academicWeek, int dateSemester) {
        if (s.getDayOfWeek() != date.getDayOfWeek()) return false;
        if (s.getSemester() != null && !s.getSemester().equals(dateSemester)) return false;
        if (s.getAcademicWeek() != null && !s.getAcademicWeek().equals(academicWeek)) return false;
        if (s.getActiveFromWeek() != null && academicWeek < s.getActiveFromWeek()) return false;
        if (s.getActiveUntilWeek() != null && academicWeek > s.getActiveUntilWeek()) return false;
        return true;
    }

    public static boolean occursOn(Schedule s, LocalDate date, int academicYear) {
        return occursOn(s, date, AcademicYearUtil.academicWeek(date, academicYear),
                AcademicYearUtil.semesterOfDate(date));
    }

    public static LocalDate dateOf(int year, int week, java.time.DayOfWeek day) {
        return LocalDate.of(year, 9, 1).with(java.time.DayOfWeek.MONDAY)
                .plusWeeks(week - 1L).plusDays(day.getValue() - 1L);
    }

    public static boolean overlaps(java.time.LocalTime start, java.time.LocalTime end,
                                   java.time.LocalTime otherStart, java.time.LocalTime otherEnd) {
        return start.isBefore(otherEnd) && otherStart.isBefore(end);
    }

    public static boolean isRecurring(Schedule s) {
        return s.getAcademicWeek() == null;
    }
}

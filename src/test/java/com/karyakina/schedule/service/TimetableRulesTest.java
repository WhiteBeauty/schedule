package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.TeacherLoad;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TimetableRulesTest {
    private final LocalDate monday = LocalDate.of(2027, 10, 11);

    private OccurrenceEditService.Slot lesson(LocalDate day, String start, String end, long teacher) {
        return new OccurrenceEditService.Slot(1L, day, LocalTime.parse(start), LocalTime.parse(end), "101",
                2L, "А", teacher, "Преподаватель", "Дисциплина", "PLANNED");
    }

    @Test
    void gapsIncludeOnlyUnoccupiedPairsBetweenLessonsOfTheSameTeacherOnTheSameDay() {
        var rows = List.of(lesson(monday, "08:15", "09:30", 1), lesson(monday, "15:15", "16:30", 1),
                lesson(monday, "09:40", "11:25", 2), lesson(monday.plusDays(1), "11:40", "13:25", 1));
        assertThat(OccurrenceEditService.gaps(rows, 1L)).isEqualTo(3);
        assertThat(OccurrenceEditService.gaps(rows, 2L)).isZero();
    }

    @Test
    void aLongLessonFillsEveryGridPositionItOverlaps() {
        var rows = List.of(lesson(monday, "08:00", "11:25", 1), lesson(monday, "13:35", "15:10", 1));
        assertThat(OccurrenceEditService.gaps(rows, 1L)).isOne();
        assertThat(OccurrenceEditService.gaps(List.of(), 1L)).isZero();
    }

    @Test
    void updatingOneSemesterPreservesTheOtherAndRejectsNegativeHours() {
        TeacherLoad load = TeacherLoad.builder().firstSemesterHours(24).secondSemesterHours(16).build();
        LoadEditService.applySemesterHours(load, Map.of("secondSemesterHours", 18));
        assertThat(load.getPlannedHours()).isEqualTo(42);
        assertThat(load.getFirstSemesterHours()).isEqualTo(24);
        assertThatThrownBy(() -> LoadEditService.applySemesterHours(load, Map.of("firstSemesterHours", -2)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

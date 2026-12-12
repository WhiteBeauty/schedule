package com.karyakina.schedule.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.LocalDate;

public record MonthLessonDto(
        Long scheduleId,
        Long instanceId,
        LocalDate date,
        String dayOfWeek,
        String startTime,
        String endTime,
        String classroom,
        String disciplineName,
        String groupName,
        Long teacherId,
        String originalTeacherName,
        String actualTeacherName,
        String status,
        boolean substituted,
        String note,
        Long groupId,
        Long actualTeacherId,
        Integer pairNumber,
        String lessonType,
        LocalDate movedFrom,
        @JsonIgnore Long teacherLoadId,
        @JsonIgnore int durationHours,
        @JsonIgnore boolean credited
) {
    @com.fasterxml.jackson.annotation.JsonProperty("roomLabel")
    public String roomLabel() {
        if (classroom == null || classroom.isBlank()) return "Аудитория не назначена";
        String room = classroom.strip();
        return room.toLowerCase(java.util.Locale.ROOT).startsWith("ауд") ? room : "ауд. " + room;
    }
}

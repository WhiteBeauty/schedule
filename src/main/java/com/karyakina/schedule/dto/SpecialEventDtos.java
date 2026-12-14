package com.karyakina.schedule.dto;

import com.karyakina.schedule.domain.UnresolvedReschedule;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

public class SpecialEventDtos {

    @Data
    @Builder
    public static class MovedPair {
        private Long scheduleId;
        private Long teacherLoadId;
        private String disciplineName;
        private String teacherName;
        private LocalDate fromDate;
        private String fromDayOfWeek;
        private LocalTime fromStartTime;
        private LocalDate toDate;
        private String toDayOfWeek;
        private LocalTime toStartTime;
        private LocalTime toEndTime;
        private String classroom;
    }

    @Data
    @Builder
    public static class UnresolvedConflict {
        private Long teacherLoadId;
        private String disciplineName;
        private String teacherName;
        private LocalDate originalDate;
        private String originalDayOfWeek;
        private LocalTime originalStartTime;
        private String reason;
    }

    public record UnresolvedRow(Long id, Long specialEventId, Long teacherLoadId, Long groupId,
                                String groupName, String disciplineName, String teacherName, LocalDate originalDate,
                                String originalDayOfWeek, LocalTime originalStartTime, Integer hours, String reason,
                                Integer academicYear, Integer semester, LocalDateTime createdAt, String kind) {
        public static UnresolvedRow from(UnresolvedReschedule item, Integer semester) {
            return new UnresolvedRow(item.getId(), item.getSpecialEventId(), item.getTeacherLoadId(), item.getGroupId(),
                    item.getGroupName(), item.getDisciplineName(), item.getTeacherName(), item.getOriginalDate(),
                    item.getOriginalDayOfWeek(), item.getOriginalStartTime(), item.getHours(), item.getReason(),
                    item.getAcademicYear(), semester, item.getCreatedAt(), item.getKind());
        }
    }

    @Data
    @Builder
    public static class Result {
        private Long eventId;
        private String type;
        private String typeLabel;
        private String groupName;
        private String disciplineName;
        private LocalDate startDate;
        private LocalDate endDate;
        private List<MovedPair> moved;
        private List<UnresolvedConflict> unresolved;
        private List<String> warnings;
    }
}

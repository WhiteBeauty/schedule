package com.karyakina.schedule.dto;

import com.karyakina.schedule.domain.Schedule;
import lombok.Builder;
import lombok.Data;

import java.util.List;

@Data @Builder
public class ScheduleGenerationResultDto {
    private String sessionId;
    private String version;
    private boolean persisted;
    private List<PlannedLessonDto> lessons;
    private List<String> comparison;
    private int totalLoadsConsidered;
    private int placedLessons;
    private int unresolvedLoads;
    private List<Schedule> createdSchedules;
    private List<String> capacityWarnings;
    private List<String> conflicts;
}

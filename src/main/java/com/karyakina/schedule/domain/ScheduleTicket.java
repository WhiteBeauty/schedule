package com.karyakina.schedule.domain;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Entity
@Table(name = "schedule_tickets")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class ScheduleTicket {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false)
    private Long scheduleId;
    private Long groupId;
    private LocalDate lessonDate;
    private String discipline;
    private String groupName;
    private String classroom;
    private String reporter;
    @Column(length = 1000, nullable = false)
    private String description;
    private LocalDateTime createdAt;
    private LocalDateTime closedAt;
    private String resolution;
}

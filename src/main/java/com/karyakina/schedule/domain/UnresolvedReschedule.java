package com.karyakina.schedule.domain;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

@Entity
@Table(name = "unresolved_reschedules")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class UnresolvedReschedule {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long specialEventId;

    private Long teacherLoadId;

    private Long groupId;

    private String groupName;

    private String disciplineName;

    private String teacherName;

    private LocalDate originalDate;

    private String originalDayOfWeek;

    private LocalTime originalStartTime;

    private Integer hours;

    @Column(length = 1000)
    private String reason;

    @Column(nullable = false)
    private Integer academicYear;

    private Integer semester;

    @CreationTimestamp
    private LocalDateTime createdAt;

    // в окне не вставших пар часы пересчёта показываем отдельно от пар
    @com.fasterxml.jackson.annotation.JsonProperty("kind")
    public String getKind() {
        if (reason != null && reason.startsWith("Пересчёт часов")) return "HOURS";
        if (reason != null && reason.startsWith("Автосоставление")) return "WEEKLY";
        return "PAIR";
    }

    public boolean belongsTo(int semesterNumber, TeacherLoad load) {
        if (semester != null || originalDate != null) return belongsTo(semesterNumber);
        if (load == null) return false;
        boolean autumn = load.getFirstSemesterHours() != null && load.getFirstSemesterHours() > 0;
        boolean spring = load.getSecondSemesterHours() != null && load.getSecondSemesterHours() > 0;
        return semesterNumber == 1 ? autumn && !spring : spring && !autumn;
    }

    public boolean belongsTo(int semesterNumber) {
        if (semester != null) return semester == semesterNumber;
        return originalDate == null
                || com.karyakina.schedule.util.AcademicYearUtil.semesterOfDate(originalDate) == semesterNumber;
    }
}

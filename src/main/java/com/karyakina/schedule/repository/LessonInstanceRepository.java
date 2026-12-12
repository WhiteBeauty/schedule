package com.karyakina.schedule.repository;

import com.karyakina.schedule.domain.LessonInstance;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

@Repository
public interface LessonInstanceRepository extends JpaRepository<LessonInstance, Long> {

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select li from LessonInstance li where li.id = :id")
    Optional<LessonInstance> lockById(@Param("id") Long id);

    @EntityGraph(attributePaths = {"schedule", "teacherLoad", "teacherLoad.teacher", "teacherLoad.group",
            "teacherLoad.discipline", "originalTeacher", "actualTeacher"})
    Optional<LessonInstance> findByScheduleIdAndLessonDate(Long scheduleId, LocalDate lessonDate);

    @EntityGraph(attributePaths = {"schedule", "teacherLoad", "teacherLoad.teacher", "teacherLoad.group",
            "teacherLoad.discipline", "originalTeacher", "actualTeacher"})
    List<LessonInstance> findByAcademicYear(Integer academicYear);

    interface CoveredHours {
        LocalDate getLessonDate();
        Integer getHours();
    }

    @Query("""
            select li.lessonDate as lessonDate, li.durationHours as hours from LessonInstance li
            where li.schedule.teacherLoad.id = :loadId and li.academicYear = :year
              and (li.status = 'INDEPENDENT_WORK'
                or (li.status = 'REPLACED' and li.confirmedAt is not null and li.teacherLoad.id <> :loadId))
            """)
    List<CoveredHours> findHoursCoveredOutsideLoad(@Param("loadId") Long loadId, @Param("year") int year);

    @Query("SELECT li FROM LessonInstance li WHERE li.originalTeacher.id = :teacherId " +
           "AND li.lessonDate BETWEEN :from AND :to")
    @EntityGraph(attributePaths = {"schedule", "teacherLoad", "teacherLoad.group", "teacherLoad.discipline", "originalTeacher", "actualTeacher"})
    List<LessonInstance> findByOriginalTeacherIdAndDateRange(
            @Param("teacherId") Long teacherId,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to);

    @EntityGraph(attributePaths = {"schedule", "teacherLoad", "teacherLoad.teacher", "teacherLoad.group", "teacherLoad.discipline"})
    List<LessonInstance> findByLessonDate(LocalDate lessonDate);

    @EntityGraph(attributePaths = {"schedule", "teacherLoad", "teacherLoad.teacher", "teacherLoad.group", "teacherLoad.discipline"})
    List<LessonInstance> findByLessonDateAndAcademicYear(LocalDate lessonDate, Integer academicYear);

    @Query("SELECT li.schedule.id FROM LessonInstance li WHERE li.lessonDate = :date")
    List<Long> findScheduleIdsByLessonDate(@Param("date") LocalDate date);

    // если занятие уже создал другой поток просто ничего не делаем
    @Modifying
    @Query(value = "INSERT INTO lesson_instances (schedule_id, lesson_date, academic_year, duration_hours, status, "
            + "teacher_load_id, original_teacher_id, actual_teacher_id, created_at) "
            + "VALUES (:scheduleId, :date, :year, :hours, 'PLANNED', :loadId, :teacherId, :teacherId, now()) "
            + "ON CONFLICT (schedule_id, lesson_date) DO NOTHING", nativeQuery = true)
    int insertPlannedIfAbsent(@Param("scheduleId") Long scheduleId, @Param("date") LocalDate date,
                              @Param("year") Integer year, @Param("hours") int hours,
                              @Param("loadId") Long loadId, @Param("teacherId") Long teacherId);

    @Query("SELECT li FROM LessonInstance li WHERE li.actualTeacher.id = :teacherId " +
           "AND li.lessonDate = :date AND li.status <> 'CANCELLED'")
    List<LessonInstance> findActiveByActualTeacherIdAndDate(@Param("teacherId") Long teacherId, @Param("date") LocalDate date);

    List<LessonInstance> findByScheduleIdIn(List<Long> scheduleIds);

    List<LessonInstance> findByTeacherLoadId(Long teacherLoadId);

    List<LessonInstance> findByOriginalTeacherIdOrActualTeacherId(Long originalTeacherId, Long actualTeacherId);

    List<LessonInstance> findByCancelledBySpecialEventId(Long specialEventId);
    List<LessonInstance> findByCancelledBySickLeaveId(Long sickLeaveId);

    @EntityGraph(attributePaths = {"schedule", "teacherLoad", "teacherLoad.teacher", "teacherLoad.group",
            "teacherLoad.discipline", "originalTeacher", "actualTeacher"})
    List<LessonInstance> findByLessonDateBetween(LocalDate from, LocalDate to);

    @Query("SELECT li FROM LessonInstance li WHERE li.status = :status " +
           "AND li.academicYear = :year AND li.lessonDate BETWEEN :from AND :to")
    @EntityGraph(attributePaths = {"schedule", "originalTeacher", "actualTeacher"})
    List<LessonInstance> findActiveReplacements(
            @Param("status") LessonInstance.Status status,
            @Param("year") Integer year, @Param("from") LocalDate from, @Param("to") LocalDate to);
}

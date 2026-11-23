package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.*;
import com.karyakina.schedule.repository.*;
import com.karyakina.schedule.util.AcademicYearUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class LoadEditService {
    private final TeacherLoadRepository loadRepository;
    private final TeacherRepository teacherRepository;
    private final StudyGroupRepository groupRepository;
    private final DisciplineRepository disciplineRepository;
    private final ScheduleRepository scheduleRepository;
    private final TeacherLoadService teacherLoadService;
    private final ScheduleService scheduleService;
    private final ScheduleWriteLock writeLock;
    private final LessonInstanceService journal;
    private final java.time.Clock clock;

    @Transactional
    public TeacherLoad update(Long id, Map<String, Object> body, String changedBy) {
        writeLock.holdUntilCommit();
        TeacherLoad load = loadRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Нагрузка не найдена"));

        Long newTeacherId = optionalLong(body.get("teacherId"));
        if (newTeacherId != null && (load.getTeacher() == null || !load.getTeacher().getId().equals(newTeacherId))) {
            Teacher newTeacher = teacherRepository.findById(newTeacherId).orElse(null);
            if (newTeacher == null) {
                throw new IllegalArgumentException("Преподаватель не найден");
            }
            List<String> conflicts = scheduleService.teacherSlotConflicts(load, newTeacher);
            if (!conflicts.isEmpty()) {
                throw new IllegalArgumentException("У преподавателя " + newTeacher.getFullName()
                        + " в это время уже есть пары: " + String.join("; ", conflicts));
            }
            journal.reassignPlannedLessons(load.getId(), newTeacher, java.time.LocalDateTime.now(clock));
            load.setTeacher(newTeacher);
        }
        Long newGroupId = optionalLong(body.get("groupId"));
        if (newGroupId != null && !newGroupId.equals(load.getGroup().getId())) {
            if (!scheduleRepository.findByTeacherLoadId(load.getId()).isEmpty()) {
                throw new IllegalArgumentException("У записи уже есть пары в расписании, "
                        + "группу у неё поменять нельзя — удалите эти пары или заведите новую запись.");
            }
            load.setGroup(groupRepository.findById(newGroupId).orElseThrow(() -> new IllegalArgumentException("Группа не найдена")));
        }
        Long newDisciplineId = optionalLong(body.get("disciplineId"));
        if (newDisciplineId != null && !newDisciplineId.equals(load.getDiscipline().getId())) {
            load.setDiscipline(disciplineRepository.findById(newDisciplineId).orElseThrow(() -> new IllegalArgumentException("Дисциплина не найдена")));
        }
        Long newYear = optionalLong(body.get("academicYear"));
        if (newYear != null && !newYear.equals(load.getAcademicYear().longValue())) {
            if (!scheduleRepository.findByTeacherLoadId(id).isEmpty()) throw new IllegalArgumentException("У нагрузки с парами нельзя менять учебный год");
            load.setAcademicYear(newYear.intValue());
        }
        if (body.get("firstSemesterHours") != null || body.get("secondSemesterHours") != null) {
            applySemesterHours(load, body);
        } else if (body.get("plannedHours") != null) {
            load.setPlannedHours(hours(optionalLong(body.get("plannedHours")), load.getPlannedHours()));
        }
        if (body.containsKey("controlPointType1")) {
            load.setControlPointType1(blankToNull(body.get("controlPointType1")));
        }
        if (body.containsKey("controlPointType2")) {
            load.setControlPointType2(blankToNull(body.get("controlPointType2")));
        }

        if (body.get("readHours") != null && !body.get("readHours").toString().isBlank()) {
            int newRead = Integer.parseInt(body.get("readHours").toString());
            if (newRead < 0) throw new IllegalArgumentException("Количество часов не может быть отрицательным");
            if (load.getReadHours() == null || newRead != load.getReadHours()) {
                teacherLoadService.updateReadHours(load.getId(), newRead, changedBy);
            }
        }
        return loadRepository.save(load);
    }

    public static void applySemesterHours(TeacherLoad load, Map<String, Object> body) {
        Long first = optionalLong(body.get("firstSemesterHours"));
        Long second = optionalLong(body.get("secondSemesterHours"));
        if (first == null && second == null) {
            int planned = hours(optionalLong(body.get("plannedHours")), load.getPlannedHours());
            boolean spring = AcademicYearUtil.getCurrentSemester() == 2;
            load.setFirstSemesterHours(spring ? 0 : planned);
            load.setSecondSemesterHours(spring ? planned : 0);
        } else {
            load.setFirstSemesterHours(hours(first, load.getFirstSemesterHours()));
            load.setSecondSemesterHours(hours(second, load.getSecondSemesterHours()));
        }
        load.setPlannedHours(hours((long) load.getFirstSemesterHours() + load.getSecondSemesterHours(), 0));
    }

    private static int hours(Long requested, Integer existing) {
        if (requested == null) return existing == null ? 0 : existing;
        if (requested < 0 || requested > Integer.MAX_VALUE) throw new IllegalArgumentException("Некорректное количество часов");
        return requested.intValue();
    }

    private static Long optionalLong(Object value) {
        if (value == null || value.toString().isBlank()) return null;
        return Long.valueOf(value.toString().trim());
    }

    private static String blankToNull(Object value) {
        return value == null || value.toString().isBlank() ? null : value.toString();
    }

}
